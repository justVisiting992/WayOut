package app.wayout

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import app.wayout.engine.Cleanness
import app.wayout.engine.Engine
import app.wayout.engine.LivingLog
import app.wayout.proxy.Countries

/**
 * The one screen (user spec): header, the big on/off key, a status line
 * with flag, country, exit IP and ping, the cleanness card, and at the
 * very bottom the country card that opens the selection menu. Share log
 * stays as a minor affordance; the living log itself is export-only.
 *
 * Every color, size and corner is set explicitly in code, in both a light
 * and a dark palette chosen from the phone's night mode. Nothing is left
 * to theme defaults: an unstyled button rendered invisible on the user's
 * phone once, and that bug does not come back.
 */
class MainActivity : Activity() {
    private class Palette(
        val bg: Int,
        val surface: Int,
        val border: Int,
        val text: Int,
        val muted: Int,
        val accent: Int,
        val accentPressed: Int,
        val danger: Int,
        val dangerPressed: Int,
        val track: Int,
    )

    private lateinit var palette: Palette
    private lateinit var powerButton: Button
    private lateinit var statusView: TextView
    private lateinit var detailView: TextView
    private lateinit var cleanPercentView: TextView
    private lateinit var cleanLevelView: TextView
    private lateinit var cleanFill: View
    private lateinit var cleanTrack: FrameLayout
    private lateinit var countryValueView: TextView
    private val handler = Handler(Looper.getMainLooper())

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 700)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LivingLog.init(this)
        Engine.loadSelection(this)
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        palette = if (dark) {
            Palette(
                bg = Color.rgb(16, 18, 20),
                surface = Color.rgb(26, 29, 32),
                border = Color.rgb(42, 46, 51),
                text = Color.rgb(242, 243, 245),
                muted = Color.rgb(155, 161, 168),
                accent = Color.rgb(46, 158, 91),
                accentPressed = Color.rgb(38, 134, 76),
                danger = Color.rgb(192, 69, 54),
                dangerPressed = Color.rgb(168, 57, 45),
                track = Color.rgb(42, 46, 51),
            )
        } else {
            Palette(
                bg = Color.rgb(247, 247, 245),
                surface = Color.WHITE,
                border = Color.rgb(227, 227, 222),
                text = Color.rgb(22, 24, 29),
                muted = Color.rgb(110, 114, 120),
                accent = Color.rgb(27, 122, 65),
                accentPressed = Color.rgb(22, 102, 54),
                danger = Color.rgb(156, 44, 32),
                dangerPressed = Color.rgb(133, 36, 26),
                track = Color.rgb(232, 232, 228),
            )
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(24))
            setBackgroundColor(palette.bg)
        }

        // Header.
        root.addView(TextView(this).apply {
            text = "WayOut"
            textSize = 30f
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setTextColor(palette.text)
        })

        // The big on/off key.
        powerButton = Button(this).apply {
            text = "Connect"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            isAllCaps = false
            setOnClickListener { toggle() }
        }
        root.addView(
            powerButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(76)).apply {
                setMargins(0, dp(28), 0, 0)
            },
        )
        stylePower(active = false)

        // Status line and detail.
        statusView = TextView(this).apply {
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(palette.text)
            setPadding(0, dp(20), 0, 0)
        }
        root.addView(statusView)
        detailView = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(palette.muted)
            setPadding(0, dp(4), 0, 0)
        }
        root.addView(detailView)

        // Cleanness card.
        val cleanCard = card()
        cleanCard.addView(TextView(this).apply {
            text = "IP CLEANNESS"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.muted)
        })
        val cleanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(10))
        }
        cleanPercentView = TextView(this).apply {
            text = "—"
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.muted)
        }
        cleanRow.addView(cleanPercentView)
        cleanLevelView = TextView(this).apply {
            text = "Not scored yet"
            textSize = 14f
            setTextColor(palette.muted)
            setPadding(dp(12), 0, 0, 0)
        }
        cleanRow.addView(cleanLevelView)
        cleanCard.addView(cleanRow)
        cleanTrack = FrameLayout(this).apply {
            background = rounded(palette.track, 3)
        }
        cleanFill = View(this).apply {
            background = rounded(palette.accent, 3)
        }
        cleanTrack.addView(cleanFill, FrameLayout.LayoutParams(0, dp(6)))
        cleanCard.addView(cleanTrack, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6)))
        root.addView(
            cleanCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, dp(24), 0, 0)
            },
        )

        // Flexible space pushes the bottom block down.
        root.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        // Share log: deliberately minor.
        val share = TextView(this).apply {
            text = "Share log"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(palette.accent)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { shareLog() }
        }
        root.addView(
            share,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(8))
            },
        )

        // Country card at the very bottom.
        val countryCard = card()
        countryCard.orientation = LinearLayout.HORIZONTAL
        countryCard.gravity = Gravity.CENTER_VERTICAL
        val countryTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        countryTexts.addView(TextView(this).apply {
            text = "EXIT COUNTRY"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.muted)
        })
        countryValueView = TextView(this).apply {
            textSize = 16f
            setTextColor(palette.text)
            setPadding(0, dp(2), 0, 0)
        }
        countryTexts.addView(countryValueView)
        countryCard.addView(countryTexts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        countryCard.addView(TextView(this).apply {
            text = "›"
            textSize = 26f
            setTextColor(palette.muted)
        })
        countryCard.setOnClickListener { showCountryDialog() }
        root.addView(countryCard)

        setContentView(root)
        refresh()
    }

    override fun onStart() {
        super.onStart()
        handler.post(ticker)
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        super.onStop()
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(16))
        background = rounded(palette.surface, 18, palette.border)
        elevation = dp(2).toFloat()
    }

    private fun rounded(color: Int, cornerDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(cornerDp).toFloat()
            setColor(color)
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun stylePower(active: Boolean) {
        val fill = if (active) palette.danger else palette.accent
        val pressed = if (active) palette.dangerPressed else palette.accentPressed
        val mask = rounded(Color.WHITE, 20)
        powerButton.setTextColor(Color.WHITE)
        powerButton.elevation = dp(4).toFloat()
        powerButton.stateListAnimator = null
        // A state list under the ripple, so the fill itself also darkens
        // while the key is pressed.
        val states = StateListDrawable()
        states.addState(intArrayOf(android.R.attr.state_pressed), rounded(pressed, 20))
        states.addState(intArrayOf(), rounded(fill, 20))
        powerButton.background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(64, 255, 255, 255)),
            states,
            mask,
        )
    }

    private fun refresh() {
        val connected = Engine.phase == Engine.Phase.CONNECTED
        val active = connected || Engine.phase != Engine.Phase.OFF && Engine.phase != Engine.Phase.FAILED
        powerButton.text = if (active) "Disconnect" else "Connect"
        stylePower(active)
        statusView.text = when {
            connected && Engine.exitIp.isNotEmpty() -> {
                val flag = Countries.flagOf(Engine.exitCountry)
                val name = Countries.nameOf(Engine.exitCountry)
                val ping = if (Engine.pingMs > 0) " · ${Engine.pingMs} ms" else ""
                "$flag $name · ${Engine.exitIp}$ping".trim()
            }
            connected -> "Connected"
            else -> Engine.statusLine
        }
        detailView.text = when {
            connected -> listOf(Engine.activeName, "SOCKS ${Engine.socksAddress}")
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
            active -> Engine.activeName
            else -> ""
        }
        // Cleanness card.
        val percent = Engine.cleanPercent
        if (percent >= 0) {
            cleanPercentView.text = "$percent%"
            cleanPercentView.setTextColor(Cleanness.scoreColor(100 - percent))
            cleanLevelView.text = when (Engine.cleanLevel) {
                "LOW" -> "Low risk"
                "MEDIUM" -> "Medium risk"
                "HIGH" -> "High risk"
                "VERY_HIGH" -> "Very high risk"
                else -> ""
            }
            cleanFill.background = rounded(Cleanness.scoreColor(100 - percent), 3)
            cleanTrack.post {
                val width = (cleanTrack.width * percent / 100f).toInt()
                cleanFill.layoutParams = FrameLayout.LayoutParams(width, dp(6))
            }
        } else {
            cleanPercentView.text = "—"
            cleanPercentView.setTextColor(palette.muted)
            cleanLevelView.text = if (connected) "Not scored yet" else "Scores when connected"
            cleanFill.layoutParams = FrameLayout.LayoutParams(0, dp(6))
        }
        // Country card.
        val selected = Countries.of(Engine.selectedCountryCode)
        countryValueView.text = if (selected != null) {
            "${selected.flag} ${selected.name}"
        } else {
            "Automatic · priority pool"
        }
    }

    private fun showCountryDialog() {
        val dialog = Dialog(this)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(),
                    0f, 0f, 0f, 0f,
                )
                setColor(palette.surface)
            }
        }
        sheet.addView(TextView(this).apply {
            text = "Exit country"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.text)
        })
        sheet.addView(TextView(this).apply {
            text = "Only exits proven to be in the country are used. With none working, the priority pool serves instead."
            textSize = 13f
            setTextColor(palette.muted)
            setPadding(0, dp(4), 0, dp(8))
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(countryRow(dialog, null, "Automatic", "Priority pool, North America and Europe first"))
        for (country in Countries.ALL) {
            list.addView(countryRow(dialog, country.code, "${country.flag}  ${country.name}", null))
        }
        val scroll = ScrollView(this).apply { addView(list) }
        sheet.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        dialog.setContentView(sheet)
        dialog.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.72).toInt())
            setGravity(Gravity.BOTTOM)
            setBackgroundDrawableResource(android.R.color.transparent)
        }
        dialog.show()
    }

    private fun countryRow(dialog: Dialog, code: String?, label: String, sub: String?): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(13), dp(8), dp(13))
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.track, 12))
            states.addState(intArrayOf(), rounded(Color.TRANSPARENT, 12))
            background = states
            setOnClickListener {
                Engine.setCountry(this@MainActivity, code)
                dialog.dismiss()
                refresh()
            }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = label
            textSize = 16f
            setTextColor(palette.text)
        })
        if (sub != null) {
            texts.addView(TextView(this).apply {
                text = sub
                textSize = 12f
                setTextColor(palette.muted)
            })
        }
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (Engine.selectedCountryCode == code) {
            row.addView(TextView(this).apply {
                text = "✓"
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.accent)
            })
        }
        return row
    }

    private fun toggle() {
        val active = Engine.phase != Engine.Phase.OFF && Engine.phase != Engine.Phase.FAILED
        if (active) {
            startService(Intent(this, WayOutVpnService::class.java).setAction(WayOutVpnService.ACTION_STOP))
            return
        }
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            startActivityForResult(prepare, 1)
        } else {
            startEngine()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) startEngine()
    }

    private fun startEngine() {
        val intent = Intent(this, WayOutVpnService::class.java).setAction(WayOutVpnService.ACTION_START)
        startForegroundService(intent)
    }

    private fun shareLog() {
        val file = LivingLog.exportFile(this)
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share log"))
    }
}
