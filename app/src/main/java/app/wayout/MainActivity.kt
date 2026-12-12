package app.wayout

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.text.TextUtils
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import app.wayout.engine.AetherSupervisor
import app.wayout.engine.Cleanness
import app.wayout.engine.CoreManager
import app.wayout.engine.Engine
import app.wayout.engine.GeoAssets
import app.wayout.engine.LivingLog
import app.wayout.engine.NarrationStep
import app.wayout.engine.SavedExits
import app.wayout.engine.Subscriptions
import app.wayout.engine.UpdateCheckResult
import app.wayout.engine.UpdateChecker
import app.wayout.engine.UpdateInfo
import app.wayout.engine.UpdatePrefs
import app.wayout.engine.formatRate
import app.wayout.engine.StepKind
import app.wayout.engine.StepTone
import app.wayout.proxy.Countries
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The one screen (user spec): header, the big on/off key, and directly
 * under the key's label ONE status rectangle with exactly three lines:
 * the proven exit's flag and country, its IP and latency (refreshed by
 * every heartbeat measurement), and the cleanness gauge as a Bettbox
 * style bar. Under it the Next exit pill, and at the very bottom the
 * country card that opens the selection menu. Tapping the rectangle
 * opens Bettbox's IP information sheet. Share log lives in the
 * settings menu; the living log itself is export-only.
 *
 * The serving config's identity is never displayed anywhere on this
 * screen: the user's traffic goes through the MASQUE entry and the exit
 * config is internal plumbing, so the user sees the exit's country, IP,
 * latency and cleanness only.
 *
 * All styling comes from DesignTokens, rebuilt on Material 3 with
 * Material You dynamic color (item 4): roles, type scale, shape scale,
 * state layers and emphasized motion. Nothing is left to theme
 * defaults: an unstyled button rendered invisible on the user's phone
 * once, and that bug does not come back.
 *
 * Sheets are M3 modal bottom sheets (SheetSession): they rise with the
 * emphasized easing while the scrim fades in, the drag handle actually
 * drags (item 5), and EVERY dismissal, drag, scrim tap, back press,
 * selection or programmatic, animates out the same way.
 */
class MainActivity : Activity() {
    private lateinit var palette: DesignTokens.Palette
    // Rajdhani, Asha's display font: headings, labels, metrics.
    // Body prose stays platform sans for legibility.
    private val rajdhaniBold: Typeface by lazy { resources.getFont(R.font.rajdhani_bold) }
    private val rajdhaniSemiBold: Typeface by lazy { resources.getFont(R.font.rajdhani_semibold) }
    private var darkMode: Boolean = false
    private lateinit var heroKey: HeroKeyView
    private lateinit var statusRow: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var notifNote: TextView
    // The connected state's rings around the key: the calm breathing
    // pulse and the one-shot burst on entering CONNECTED. Both are
    // PulseRingViews animated through view properties only.
    private lateinit var pulseRing: PulseRingView
    private lateinit var burstRing: PulseRingView
    private var pulseAnimator: ObjectAnimator? = null
    private var burstAnimator: ObjectAnimator? = null
    private var lastRingPhase: Engine.Phase = Engine.Phase.OFF
    // Windscribe copy: ConnectionViewmodel drops the first state, then
    // a Connected or Disconnected state plays LongPress on the connect
    // button. Null until the first refresh, so opening the app on an
    // already connected session stays silent.
    private var lastHapticPhase: Engine.Phase? = null
    // Instant decor (user order): a press repaints the key at once,
    // the engine job runs behind it. The optimistic phase paints
    // until the real phase catches up or the window lapses, then the
    // real phase rules again. It never drives the engine.
    private var optimisticPhase: Engine.Phase? = null
    private var optimisticAtMs: Long = 0L
    // Line 2's live dot: pulses once per heartbeat update while visible.
    private lateinit var liveDot: View
    private var dotAnimator: ObjectAnimator? = null
    private lateinit var glowBack: View
    private lateinit var glowFront: View
    private var glowOnFront: Boolean = true
    private var glowColorShown: Int = 0
    private var glowAnimator: ValueAnimator? = null
    private lateinit var statusCard: LinearLayout
    private lateinit var starView: ImageView
    private lateinit var pinView: ImageView
    private lateinit var line1View: TextView
    private lateinit var line2View: TextView
    private lateinit var line3Row: LinearLayout
    private lateinit var percentView: TextView
    private lateinit var levelView: TextView
    private lateinit var gaugeBar: GradientBar
    // The connecting percent as displayed: it tweens to each phase
    // floor, then creeps toward the phase ceiling so the gauge never
    // sits still through a long entry hunt.
    private var connectShown: Float = 0f
    private var connectAnimator: ValueAnimator? = null
    private var connectTarget: Float = -1f
    private lateinit var nextExitButton: Button
    // The big traffic widget under the status card: current rates,
    // a live 60 second graph, and the session total as numbers.
    private lateinit var trafficCard: LinearLayout
    private lateinit var trafficDownView: TextView
    private lateinit var trafficUpView: TextView
    private lateinit var trafficTotalView: TextView
    private lateinit var trafficPeakView: TextView
    private lateinit var trafficGraph: TrafficGraphView
    private var trafficLastSeq: Long = -1L
    // The open Session steps sheet, while it is open: its list, its
    // scroll view, and the steps already rendered, so refresh() can
    // append new steps live and keep the list pinned to the newest.
    private var historySession: SheetSession? = null
    private var historyList: LinearLayout? = null
    private var historyScroll: ScrollView? = null
    private var historyRendered: List<NarrationStep> = emptyList()
    private val historyTimeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private lateinit var countryValueView: TextView
    private val handler = Handler(Looper.getMainLooper())

    /** One row of the split tunneling app list: an installed app the user can pick, loaded off the UI thread. */
    private data class AppEntry(
        val packageName: String,
        val label: String,
        val icon: Drawable?,
        val system: Boolean,
    )

    // The latency shown on line 2; it tweens to each new heartbeat
    // measurement instead of snapping.
    private var pingShown: Long = -1
    private var pingTarget: Long = -1
    private var pingAnimator: ValueAnimator? = null

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 700)
        }
    }

    // Every layout length is relative: token dp values are fractions
    // of a 411dp reference width, scaled by the actual screen width.
    // Hairlines stay 1dp and touch targets keep the 48dp floor.
    private fun dp(value: Int): Int {
        val metrics = resources.displayMetrics
        if (value <= 1) return (value * metrics.density).toInt()
        val widthDp = metrics.widthPixels / metrics.density
        val scale = (widthDp / 411f).coerceIn(0.85f, 1.15f)
        val scaled = (value * metrics.density * scale).toInt()
        return if (value >= DesignTokens.Component.MinTouchDp) {
            maxOf(scaled, (DesignTokens.Component.MinTouchDp * metrics.density).toInt())
        } else scaled
    }

    // Responsive main layout (user ruling, 2026-12-11): main-screen
    // distances are fractions of the screen, never absolute lengths,
    // so the whole stack fits tall and short phones alike. Touch
    // targets keep their 48dp floor regardless.
    private fun pctH(fraction: Float): Int =
        (resources.displayMetrics.heightPixels * fraction).toInt()

    private fun pctW(fraction: Float): Int =
        (resources.displayMetrics.widthPixels * fraction).toInt()

    /** The hero key's laid-out size in px, fraction-derived in onCreate. */
    private var keySizePx: Int = 0

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LivingLog.init(this)
        Engine.loadSelection(this)
        // Country menu decor first (user report 2026-12-12): count
        // cached-list countries and load the subscription and saved
        // stores on a background thread at start, so touching the
        // country card opens the sheet at once instead of paying
        // the parse on the main thread.
        Countries.prewarm(this)
        Thread({
            runCatching { Subscriptions.all(applicationContext) }
            runCatching { SavedExits.all(applicationContext) }
        }, "wayout-menu-prewarm").apply { isDaemon = true }.start()
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val themeMode = DesignTokens.themeModeById(Engine.appThemeId(this))
        val dark = DesignTokens.themeIsDark(themeMode, systemDark)
        darkMode = dark
        palette = DesignTokens.themedPalette(themeMode, Engine.pureBlack(this), systemDark)
        val space = DesignTokens.Space

        // One uniform background for the whole app: the window
        // background itself is the surface (the theme names it too,
        // for the frames before this runs), so the system bar area,
        // which shows the window background on current Android, can
        // never read as a darker strip above the wordmark.
        window.setBackgroundDrawable(ColorDrawable(palette.surface))
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = palette.surface
        window.navigationBarColor = palette.surface
        if (!dark) {
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Fractions of the screen: the wordmark top sits about
            // 6 percent of the height down, breathing below the
            // status bar, neither stuck to the ceiling nor under
            // the old 10 percent dead band. Side padding from the
            // width. The bottom inset is the same 6 percent
            // fraction (user order 2026-12-12): the country
            // rectangle's distance from the bottom equals the
            // wordmark's distance from the top, never stuck to
            // the bottom edge. The weighted spacer further down
            // absorbs the free space, so the country card stays
            // at that bottom distance and always fully on screen.
            setPadding(pctW(0.055f), pctH(0.06f), pctW(0.055f), pctH(0.06f))
            background = ambientBackground()
            // The ambient glow overflows its section on purpose.
            clipChildren = false
        }

        // Header: the wordmark (M3 headlineLarge, light, no tracking)
        // at the left, the settings button at the right (user ruling,
        // 2026-12-10). The wordmark keeps its typeface, size and color;
        // it just stops being centered.
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleColumn.addView(
            TextView(this).apply {
                text = "WayOut"
                textSize = DesignTokens.Type.Wordmark
                typeface = rajdhaniBold
                letterSpacing = DesignTokens.Type.WordmarkSpacing
                gravity = Gravity.START
                setTextColor(palette.onSurface)
                setLineSpacing(0f, 1.15f)
            },
        )
        titleColumn.addView(TextView(this).apply {
            text = "SEAMLESS CONNECTION"
            textSize = DesignTokens.Type.Label
            letterSpacing = 0.18f
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(2), 0, 0)
        })
        headerRow.addView(
            titleColumn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        // Share proxy button, another rounded square at the left
        // side of the About button (user order 2026-12-12), same
        // sizing language as the gear. One tap reaches the QR.
        val shareProxyButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_share)
            setColorFilter(palette.onSurface)
            contentDescription = "Share proxy"
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
                rounded(palette.surfaceContainer, DesignTokens.Radius.Chip + 4, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Chip + 4),
            )
            setOnClickListener { showShareProxyPanel() }
        }
        addPressScale(shareProxyButton)
        headerRow.addView(
            shareProxyButton,
            LinearLayout.LayoutParams(
                dp(DesignTokens.Component.MinTouchDp),
                dp(DesignTokens.Component.MinTouchDp),
            ).apply { rightMargin = dp(DesignTokens.Space.S2) },
        )
        // About button, another rounded square at the left side of
        // the settings button (user order 2026-12-12), same sizing
        // language as the gear.
        val aboutButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_info)
            setColorFilter(palette.onSurface)
            contentDescription = "About"
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
                rounded(palette.surfaceContainer, DesignTokens.Radius.Chip + 4, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Chip + 4),
            )
            setOnClickListener { showAboutPanel() }
        }
        addPressScale(aboutButton)
        headerRow.addView(
            aboutButton,
            LinearLayout.LayoutParams(
                dp(DesignTokens.Component.MinTouchDp),
                dp(DesignTokens.Component.MinTouchDp),
            ).apply { rightMargin = dp(DesignTokens.Space.S2) },
        )
        val settingsButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_settings)
            setColorFilter(palette.onSurface)
            contentDescription = "Settings"
            // A 48dp touch target around the 24dp gear.
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
                rounded(palette.surfaceContainer, DesignTokens.Radius.Chip + 4, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Chip + 4),
            )
            setOnClickListener { showSettingsPanel() }
        }
        addPressScale(settingsButton)
        headerRow.addView(
            settingsButton,
            LinearLayout.LayoutParams(
                dp(DesignTokens.Component.MinTouchDp),
                dp(DesignTokens.Component.MinTouchDp),
            ),
        )
        root.addView(headerRow)

        // The hero key section: two stacked glow washes (cross-faded on
        // state changes) behind a column holding the circular key and
        // its label. The glow views are laid out at the key's size and
        // scaled up, so the wash can spill past the section without
        // inflating its height.
        val keySection = FrameLayout(this).apply { clipChildren = false }
        // One vertical rhythm for the main stack, as a fraction of
        // the screen height, capped so tall phones stay calm and
        // floored so short phones keep breathing room.
        val mainGap = pctH(0.022f).coerceIn(dp(10), dp(24))
        // The key is a fraction of the width and of the height,
        // whichever is smaller, capped at its design size: it
        // shrinks on short screens instead of pushing the country
        // card off the bottom.
        val keySize = minOf(
            pctW(0.44f),
            pctH(0.21f),
            dp(DesignTokens.Component.KeyDiameterDp + 2 * DesignTokens.Component.KeyHaloDp),
        )
        keySizePx = keySize
        glowBack = View(this)
        glowFront = View(this)
        for (glow in listOf(glowBack, glowFront)) {
            glow.scaleX = DesignTokens.Component.GlowSizeDp.toFloat() /
                (DesignTokens.Component.KeyDiameterDp + 2 * DesignTokens.Component.KeyHaloDp)
            glow.scaleY = glow.scaleX
            // Center the wash on the disc, above the section's middle.
            glow.translationY = -pctH(0.035f).toFloat()
            keySection.addView(
                glow,
                FrameLayout.LayoutParams(keySize, keySize).apply { gravity = Gravity.CENTER },
            )
        }
        glowFront.background = glowDrawable(palette.primary)
        glowFront.alpha = 1f
        glowBack.alpha = 0f
        glowColorShown = palette.primary
        // The connected rings, under the key column: same size, same
        // center. Hidden until refresh() runs them; they draw one
        // static circle each and are animated by properties only.
        pulseRing = PulseRingView(this).apply {
            ringColor = palette.connectedGreen
            visibility = View.GONE
        }
        burstRing = PulseRingView(this).apply {
            ringColor = palette.connectedGreen
            visibility = View.GONE
        }
        for (ring in listOf(pulseRing, burstRing)) {
            keySection.addView(
                ring,
                FrameLayout.LayoutParams(keySize, keySize).apply {
                    // Top-aligned with the key itself (the column starts
                    // with the key), so the ring's center is the disc's
                    // center exactly; CENTER gravity would sink it by
                    // half the label and status height below.
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                },
            )
        }
        val keyColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        heroKey = HeroKeyView(this).apply {
            contentDescription = "Connect"
            // Windscribe copy: hapticClickable plays ContextClick, then
            // runs the click. Named adaptation, user order 2026-12-12:
            // one platform step stronger, VIRTUAL_KEY for CONTEXT_CLICK.
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                toggle()
            }
        }
        keyColumn.addView(
            heroKey,
            LinearLayout.LayoutParams(keySize, keySize).apply { gravity = Gravity.CENTER_HORIZONTAL },
        )
        // The status row under the key: the narration pill takes the
        // row's width, and the Next exit button rides at its right side
        // (the same rotation the notification's Next exit action runs).
        // Both share one height so the row reads as one object. The row
        // is gone while Off, with the pill; inside the row the button
        // keeps its own rule (enabled only while connected, dimmed
        // otherwise).
        statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // The live status line: a running caption of the engine's
        // current action (Engine.displayStatus), the Aether stage while
        // the entry rises, wave progress, proofs, failovers, cleanness,
        // entry events. One line in the row; a long caption ellipsizes
        // instead of pushing the button off the row.
        statusView = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            gravity = Gravity.CENTER
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.2f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            // The status line is a pill: a tinted rounded surface with
            // comfortable padding, one calm object. It is also the tap
            // target for the session steps sheet, and the ripple plus
            // press scale make that visible.
            setPadding(dp(space.S3), dp(6), dp(space.S3), dp(6))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
                rounded(palette.surfaceContainer, DesignTokens.Radius.Full, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Full),
            )
            contentDescription = "Status. Tap for this session's steps."
            setOnClickListener { showHistorySheet() }
        }
        addPressScale(statusView)
        statusRow.addView(
            statusView,
            LinearLayout.LayoutParams(0, dp(DesignTokens.Component.MinTouchDp), 1f),
        )
        // Next exit: an M3 tonal button, secondaryContainer fill,
        // onSecondaryContainer text, full-round shape, sized to the
        // status pill so the row is one height throughout.
        nextExitButton = Button(this).apply {
            text = "Next exit"
            textSize = DesignTokens.Type.Detail
            typeface = rajdhaniBold
            isAllCaps = false
            setTextColor(palette.onSecondaryContainer)
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            minWidth = 0
            setPadding(dp(space.S3), 0, dp(space.S3), 0)
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSecondaryContainer)),
                rounded(palette.secondaryContainer, DesignTokens.Radius.Full, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Full),
            )
            contentDescription = "Next exit. Switch to another checked exit."
            setOnClickListener { Engine.nextExit() }
            // The skip-next line icon, tinted to the label color.
            val nextIcon = getDrawable(R.drawable.ic_next)?.mutate()?.apply {
                setTint(palette.onSecondaryContainer)
            }
            if (nextIcon != null) {
                setCompoundDrawablesWithIntrinsicBounds(nextIcon, null, null, null)
                compoundDrawablePadding = dp(4)
            }
        }
        addPressScale(nextExitButton)
        statusRow.addView(
            nextExitButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(DesignTokens.Component.MinTouchDp),
            ).apply { marginStart = dp(space.S2) },
        )
        keyColumn.addView(
            statusRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                // One rhythm for the whole top stack (user ruling,
                // 2026-12-10): the gap between the wordmark and the
                // key is S4, so S4 also separates the key from the
                // status row, the status row from the status card,
                // and the card from the traffic widgets.
            ).apply { setMargins(0, mainGap, 0, 0) },
        )
        // The notification permission note (issue 2): shown only while
        // connecting or connected with the permission denied, because
        // that is exactly when the missing persistent notification
        // matters. Tapping it asks again, or opens the notification
        // settings when the system will not ask anymore.
        notifNote = TextView(this).apply {
            text = "Notifications are off, so the persistent notification cannot show. Tap to allow."
            textSize = DesignTokens.Type.Small
            gravity = Gravity.CENTER
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.25f)
            setPadding(dp(space.S2), dp(4), dp(space.S2), 0)
            visibility = View.GONE
            setOnClickListener { askNotificationsAgain() }
        }
        keyColumn.addView(
            notifNote,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(space.S1 / 2), 0, 0)
            },
        )
        keySection.addView(
            keyColumn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            keySection,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, mainGap, 0, 0) },
        )

        // The status rectangle (item 1): one filled M3 card, three
        // lines. Line 1: flag + country. Line 2: exit IP + latency (or
        // the connect percentage while connecting). Line 3: the
        // cleanness gauge as a bar, Bettbox style, with the percent and
        // the level word. The whole rectangle opens the cleanness
        // sheet, as the old cleanness card did.
        statusCard = filledCard().apply {
            setPadding(pctW(0.045f), pctH(0.014f), pctW(0.045f), pctH(0.014f))
        }
        statusCard.contentDescription = "Connection status. Tap for full IP information."
        line1View = TextView(this).apply {
            textSize = DesignTokens.Type.Status
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
            setLineSpacing(0f, 1.2f)
            runCatching { fontFeatureSettings = "tnum" }
        }
        // Country at its original left place; star and pin aligned
        // to the right, after the country name. Tappable signs,
        // full opacity when active, dimmed when not, hidden unless
        // a proven exit is serving.
        val line1Row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // Unicolor vector signs, tinted by state. Never emoji.
        starView = ImageView(this).apply {
            setImageResource(R.drawable.ic_star)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            minimumWidth = dp(DesignTokens.Component.MinTouchDp)
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
            contentDescription = "Save this exit"
            visibility = View.GONE
            setOnClickListener {
                Engine.toggleStarActive(this@MainActivity)
                refresh()
            }
        }
        pinView = ImageView(this).apply {
            setImageResource(R.drawable.ic_pin)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            minimumWidth = dp(DesignTokens.Component.MinTouchDp)
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
            contentDescription = "Pin this exit"
            visibility = View.GONE
            setOnClickListener {
                Engine.togglePinActive(this@MainActivity)
                refresh()
            }
        }
        addPressScale(starView)
        addPressScale(pinView)
        line1Row.addView(
            line1View,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        line1Row.addView(starView)
        line1Row.addView(pinView)
        statusCard.addView(line1Row)
        // Line 2 rides in a row with the live dot: the dot sits beside
        // the latency and pulses once per heartbeat update while
        // connected, so the line reads as alive, not static text.
        val line2Row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(space.S1 / 2), 0, 0)
        }
        liveDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.connectedGreen)
            }
            visibility = View.GONE
        }
        line2Row.addView(
            liveDot,
            LinearLayout.LayoutParams(dp(8), dp(8)).apply { setMargins(0, 0, dp(6), 0) },
        )
        line2View = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.25f)
            runCatching { fontFeatureSettings = "tnum" }
        }
        line2Row.addView(line2View)
        statusCard.addView(line2Row)
        line3Row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(space.S1), 0, 0)
        }
        percentView = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
            runCatching { fontFeatureSettings = "tnum" }
        }
        line3Row.addView(percentView)
        levelView = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(dp(space.S1), 0, 0, 0)
        }
        line3Row.addView(levelView)
        // The gauge's gradient runs red to green: the filled part is
        // clipped at the cleanness percent, so a clean exit fills green.
        gaugeBar = GradientBar(Cleanness.gradientColors().reversedArray())
        line3Row.addView(
            gaugeBar.root,
            LinearLayout.LayoutParams(0, dp(DesignTokens.Component.BarHeightDp), 1f).apply {
                setMargins(dp(space.S2), 0, 0, 0)
            },
        )
        statusCard.addView(line3Row)
        statusCard.setOnClickListener { showCleannessSheet() }
        root.addView(
            statusCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, mainGap, 0, 0)
            },
        )

        // One big traffic widget under the status card (user order,
        // 2026-12-12, replacing the two speed and total widgets):
        // Traffic title with Last 60 seconds, download and upload
        // current rates, a live two-line graph of the last 60
        // seconds, and the session total shown only by numbers.
        // Samples come from the service stats poll on Engine, one
        // per second; this screen only reads them.
        trafficCard = filledCard().apply {
            setPadding(pctW(0.045f), pctH(0.014f), pctW(0.045f), pctH(0.014f))
            visibility = View.GONE
        }
        val trafficHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        trafficHeader.addView(TextView(this).apply {
            text = "Traffic"
            textSize = DesignTokens.Type.Detail
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        trafficHeader.addView(TextView(this).apply {
            text = "Last 60 seconds"
            textSize = DesignTokens.Type.Label
            setTextColor(palette.onSurfaceVariant)
        })
        trafficCard.addView(trafficHeader)
        val trafficRates = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, pctH(0.008f), 0, 0)
        }
        fun rateColumn(label: String): TextView {
            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            column.addView(TextView(this).apply {
                text = label
                textSize = DesignTokens.Type.Label
                setTextColor(palette.onSurfaceVariant)
            })
            val value = TextView(this).apply {
                text = "0 B/s"
                textSize = DesignTokens.Type.Status
                typeface = rajdhaniBold
                setTextColor(palette.onSurface)
                setPadding(0, dp(2), 0, 0)
                runCatching { fontFeatureSettings = "tnum" }
            }
            column.addView(value)
            trafficRates.addView(
                column,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            return value
        }
        trafficDownView = rateColumn("↓ Download")
        trafficUpView = rateColumn("↑ Upload")
        trafficCard.addView(trafficRates)
        trafficPeakView = TextView(this).apply {
            text = ""
            textSize = DesignTokens.Type.Label
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, pctH(0.006f), 0, 0)
            runCatching { fontFeatureSettings = "tnum" }
        }
        trafficCard.addView(trafficPeakView)
        trafficGraph = TrafficGraphView(palette.connectedGreen, palette.outline, palette.outlineVariant)
        trafficCard.addView(
            trafficGraph,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                pctH(0.085f).coerceAtLeast(dp(56)),
            ),
        )
        trafficTotalView = TextView(this).apply {
            text = ""
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, pctH(0.008f), 0, 0)
            runCatching { fontFeatureSettings = "tnum" }
        }
        trafficCard.addView(trafficTotalView)
        root.addView(
            trafficCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, mainGap, 0, 0)
            },
        )

        // Flexible space pushes the bottom block down.
        root.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        // Country card at the very bottom: an M3 outlined card.
        val countryCard = outlinedCard().apply {
            setPadding(pctW(0.045f), pctH(0.014f), pctW(0.045f), pctH(0.014f))
        }
        countryCard.orientation = LinearLayout.HORIZONTAL
        countryCard.gravity = Gravity.CENTER_VERTICAL
        countryCard.contentDescription = "Exit country. Tap to choose."
        val countryTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        countryTexts.addView(TextView(this).apply {
            text = "EXIT COUNTRY"
            textSize = DesignTokens.Type.Label
            typeface = rajdhaniBold
            setTextColor(palette.onSurfaceVariant)
        })
        countryValueView = TextView(this).apply {
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
            setPadding(0, dp(2), 0, 0)
        }
        countryTexts.addView(countryValueView)
        countryCard.addView(countryTexts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        countryCard.addView(TextView(this).apply {
            text = "›"
            textSize = 26f
            setTextColor(palette.onSurfaceVariant)
        })
        countryCard.setOnClickListener { showCountryDialog() }
        addPressScale(countryCard)
        root.addView(countryCard)

        setContentView(root)
        refresh()
        maybeAutoUpdateCheck()
    }

    override fun onResume() {
        super.onResume()
        // Audit C5: returning to the app rechecks the chain.
        Engine.onWake()
    }

    override fun onStart() {
        super.onStart()
        if (::heroKey.isInitialized) heroKey.setMotionEnabled(true)
        handler.post(ticker)
        if (::pulseRing.isInitialized) updateRings(force = true)
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        // The rings run only while the activity is started.
        pulseAnimator?.cancel()
        pulseAnimator = null
        burstAnimator?.cancel()
        burstAnimator = null
        dotAnimator?.cancel()
        dotAnimator = null
        // Nothing animates while the activity is paused: the key's
        // pulse stops and the glow snaps to its settled state.
        if (::heroKey.isInitialized) heroKey.setMotionEnabled(false)
        glowAnimator?.cancel()
        glowAnimator = null
        if (::glowFront.isInitialized && ::glowBack.isInitialized) {
            val shownGlow = if (glowOnFront) glowFront else glowBack
            val hiddenGlow = if (glowOnFront) glowBack else glowFront
            shownGlow.alpha = 1f
            hiddenGlow.alpha = 0f
        }
        pingAnimator?.cancel()
        super.onStop()
    }

    // ------------------------------------------------- rings, dot, press

    /**
     * Drives the two key rings from the phase. CONNECTED (which means
     * proven) is the only state they run in: entering it fires the
     * one-shot burst once, then the breathing pulse owns the state.
     * Both animate view properties only (scale and alpha, composited),
     * so the cost is the compositor's, not the app's.
     */
    private fun updateRings(force: Boolean = false) {
        if (!::pulseRing.isInitialized) return
        val phase = Engine.phase
        val entering = phase == Engine.Phase.CONNECTED && lastRingPhase != Engine.Phase.CONNECTED
        if (!force && !entering && phase == lastRingPhase) return
        lastRingPhase = phase
        if (phase != Engine.Phase.CONNECTED) {
            stopPulse()
            return
        }
        if (entering) fireBurst()
        startPulse()
    }

    private fun startPulse() {
        pulseRing.visibility = View.VISIBLE
        if (!ValueAnimator.areAnimatorsEnabled()) {
            // Reduced motion: a static green ring at rest alpha, and
            // nothing runs.
            pulseAnimator?.cancel()
            pulseAnimator = null
            pulseRing.scaleX = 1f
            pulseRing.scaleY = 1f
            pulseRing.alpha = 0.85f
            return
        }
        if (pulseAnimator?.isRunning == true) return
        pulseRing.scaleX = 1f
        pulseRing.scaleY = 1f
        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            pulseRing,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.10f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.10f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.85f, 0f),
        ).apply {
            duration = 2400
            interpolator = DecelerateInterpolator()
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.RESTART
            start()
        }
    }

    private fun stopPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        if (::pulseRing.isInitialized) pulseRing.visibility = View.GONE
    }

    /** The one-shot burst on entering CONNECTED: one ring out to 1.35, fading, about 600 ms, once per connect. */
    private fun fireBurst() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        burstAnimator?.cancel()
        burstRing.visibility = View.VISIBLE
        burstRing.scaleX = 1f
        burstRing.scaleY = 1f
        burstRing.alpha = 0.8f
        burstAnimator = ObjectAnimator.ofPropertyValuesHolder(
            burstRing,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.35f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.35f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.8f, 0f),
        ).apply {
            duration = 600
            interpolator = DecelerateInterpolator()
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    burstRing.visibility = View.GONE
                }
            })
            start()
        }
    }

    /** One alpha pulse of the live dot, fired when the heartbeat lands a new latency on line 2. */
    private fun pulseDot() {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            liveDot.alpha = 1f
            return
        }
        dotAnimator?.cancel()
        liveDot.alpha = 0.25f
        dotAnimator = ObjectAnimator.ofFloat(liveDot, View.ALPHA, 0.25f, 1f).apply {
            duration = DesignTokens.Motion.ExpandMs
            interpolator = DesignTokens.Motion.emphasizedDecelerate()
            start()
        }
    }

    /**
     * Press feedback: a slight scale to 0.98 on touch down and back on
     * release, alongside whatever ripple the view already carries. The
     * listener never consumes the event, so clicks and ripples behave
     * exactly as before.
     */
    private fun addPressScale(view: View) {
        view.setOnTouchListener { v, event ->
            if (ValueAnimator.areAnimatorsEnabled()) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN ->
                        v.animate().scaleX(0.98f).scaleY(0.98f).setDuration(DesignTokens.Motion.PressMs).setInterpolator(DesignTokens.Motion.emphasized()).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f).setDuration(DesignTokens.Motion.PressReleaseMs).setInterpolator(DesignTokens.Motion.emphasizedDecelerate()).start()
                }
            }
            false
        }
    }

    // ------------------------------------------------------- notifications

    private val reqNotifications = 42

    private fun notificationsGranted(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /**
     * The Android 13+ runtime request (issue 2): declaring
     * POST_NOTIFICATIONS is not enough, the permission is denied until
     * asked for, and without it the persistent notification never
     * shows. Asked on every Connect tap while ungranted.
     */
    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 && !notificationsGranted()) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), reqNotifications)
        }
    }

    /** The note's tap: ask again while the system still allows asking, else open the app's notification settings. */
    private fun askNotificationsAgain() {
        if (Build.VERSION.SDK_INT >= 33 &&
            shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), reqNotifications)
            return
        }
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                },
            )
        }.onFailure { requestNotificationsIfNeeded() }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqNotifications) refresh()
    }

    // -------------------------------------------------------------- styling

    /** An M3 filled card: surfaceContainer, large radius, outlineVariant hairline, no shadow. */
    private fun filledCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = DesignTokens.Component.CardPaddingDp
        setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(DesignTokens.Radius.Card).toFloat()
            setColor(palette.surfaceContainer)
            setStroke(dp(1), palette.outlineVariant)
        }
        elevation = dp(DesignTokens.Component.CardElevationDp).toFloat()
    }

    /** An M3 outlined card: surface fill, outlineVariant border. */
    private fun outlinedCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = DesignTokens.Component.CardPaddingDp
        setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(DesignTokens.Radius.Card).toFloat()
            setColor(palette.surface)
            setStroke(dp(1), palette.outlineVariant)
        }
    }

    private fun rounded(color: Int, cornerDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(cornerDp).toFloat()
            setColor(color)
            if (stroke != null) setStroke(dp(1), stroke)
        }

    /** The M3 pressed state layer of [on] at 12%, as a ripple color. */
    private fun rippleOf(on: Int): Int =
        Color.argb(
            (DesignTokens.StateLayer.Pressed * 255).roundToInt(),
            Color.red(on), Color.green(on), Color.blue(on),
        )

    /**
     * One static radial gradient per glow state: the state color at low
     * alpha in the center, fading to transparent at the radius. Near
     * invisible in light mode by design (the wash is a dark mode
     * pleasure; light mode keeps only a hint of it).
     */
    /**
     * The ambient canvas, Asha's lite glowy background: the theme
     * surface washed by two soft radial glows, emerald from the top
     * and a faint sky from the bottom corner. Alpha stays low so
     * cards and text keep their contrast in every theme; pure black
     * keeps only a whisper so true black stays true.
     */
    private fun ambientBackground(): android.graphics.drawable.LayerDrawable {
        val accent = palette.primary
        val sky = if (darkMode) 0xFF38BDF8.toInt() else 0xFF0284C7.toInt()
        val pureBlack = palette.surface == Color.BLACK
        val topAlpha = when {
            pureBlack -> 18
            darkMode -> 34
            else -> 22
        }
        val bottomAlpha = when {
            pureBlack -> 10
            darkMode -> 20
            else -> 14
        }
        fun wash(color: Int, alpha: Int, centerX: Float, centerY: Float) =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = resources.displayMetrics.widthPixels * 0.95f
                setGradientCenter(centerX, centerY)
                colors = intArrayOf(
                    Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color)),
                    Color.TRANSPARENT,
                )
            }
        return android.graphics.drawable.LayerDrawable(
            arrayOf(
                android.graphics.drawable.ColorDrawable(palette.surface),
                wash(accent, topAlpha, 0.5f, -0.05f),
                wash(sky, bottomAlpha, 1.05f, 1.05f),
            ),
        )
    }

    private fun glowDrawable(color: Int): GradientDrawable {
        val alpha = if (darkMode) 56 else 26
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            gradientType = GradientDrawable.RADIAL_GRADIENT
            // Local radius: the glow view is laid out at key size and
            // scaled to GlowSizeDp, so this radius lands at half the
            // glow's displayed size.
            gradientRadius = (
                if (keySizePx > 0) keySizePx
                else dp(DesignTokens.Component.KeyDiameterDp + 2 * DesignTokens.Component.KeyHaloDp)
            ).toFloat() / 2f
            colors = intArrayOf(
                Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color)),
                Color.TRANSPARENT,
            )
        }
    }

    /**
     * Cross-fades the ambient glow to a new state color over the token
     * fade: the hidden wash takes the new gradient and fades in while
     * the shown one fades out. Both washes are translucent, so the
     * overlap mid-fade is a true blend, not a dip.
     */
    private fun setGlow(color: Int, animate: Boolean) {
        if (color == glowColorShown) return
        glowColorShown = color
        val incoming = if (glowOnFront) glowBack else glowFront
        val outgoing = if (glowOnFront) glowFront else glowBack
        incoming.background = glowDrawable(color)
        glowOnFront = !glowOnFront
        glowAnimator?.cancel()
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            incoming.alpha = 1f
            outgoing.alpha = 0f
            glowAnimator = null
            return
        }
        glowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DesignTokens.Component.GlowFadeMs
            addUpdateListener { animator ->
                val f = animator.animatedValue as Float
                incoming.alpha = f
                outgoing.alpha = 1f - f
            }
            start()
        }
    }

    // --------------------------------------------------- the gradient bar

    /**
     * Bettbox's gradient bar, shared by the status rectangle (line 3)
     * and the cleanness sheet's score card: the full gradient dimmed as
     * the track, full strength inside a clip frame only as wide as the
     * value (so colors sit at their true positions, clipped at the
     * value, never stretched into it), and a ring marker at the value.
     * Widths are applied on layout and on every setValue, so the bar is
     * correct at any width.
     */
    /**
     * Live traffic graph: two lines, download and upload, one point
     * per second over the last 60 seconds. Ring buffers of 60, no
     * allocation in onDraw beyond the paths reused each frame.
     */
    private inner class TrafficGraphView(
        private val downColor: Int,
        private val upColor: Int,
        private val gridColor: Int,
    ) : View(this@MainActivity) {
        private val down = LongArray(60)
        private val up = LongArray(60)
        private var count = 0
        private var head = 0
        private val downPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = downColor
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val upPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = upColor
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val gridPaint = Paint().apply {
            color = gridColor
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
            alpha = 90
        }
        private val path = Path()

        fun addSample(downBps: Long, upBps: Long) {
            down[head] = downBps.coerceAtLeast(0L)
            up[head] = upBps.coerceAtLeast(0L)
            head = (head + 1) % 60
            if (count < 60) count++
            invalidate()
        }

        fun clear() {
            count = 0
            head = 0
            invalidate()
        }

        fun peakBps(): Long {
            var peak = 0L
            for (i in 0 until count) {
                if (down[i] > peak) peak = down[i]
                if (up[i] > peak) peak = up[i]
            }
            return peak
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            // Baseline and one mid grid line, hairlines only.
            canvas.drawLine(0f, h - 1f, w, h - 1f, gridPaint)
            canvas.drawLine(0f, h / 2f, w, h / 2f, gridPaint)
            if (count == 0) return
            val peak = peakBps().coerceAtLeast(1L).toFloat()
            fun drawLine(values: LongArray, paint: Paint) {
                path.reset()
                for (i in 0 until count) {
                    val index = (head - count + i + 60) % 60
                    val x = if (count == 1) w else w * i / 59f
                    val y = h - (values[index] / peak) * (h * 0.92f) - h * 0.04f
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                canvas.drawPath(path, paint)
            }
            drawLine(up, upPaint)
            drawLine(down, downPaint)
        }
    }

    private inner class GradientBar(private val colors: IntArray) {
        val root: FrameLayout = FrameLayout(this@MainActivity)
        private val fillClip: FrameLayout = FrameLayout(this@MainActivity).apply { clipChildren = true }
        private val fillView: View = View(this@MainActivity)
        private val track: View = View(this@MainActivity)
        private val marker: View = View(this@MainActivity)
        private var fraction: Float = 0f
        private var markerColor: Int = Color.TRANSPARENT

        init {
            val h = dp(DesignTokens.Component.BarHeightDp)
            applyGradient()
            root.addView(track, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, h))
            fillClip.addView(fillView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, h))
            root.addView(fillClip, FrameLayout.LayoutParams(0, h))
            root.addView(
                marker,
                FrameLayout.LayoutParams(
                    dp(DesignTokens.Component.BarMarkerDp),
                    dp(DesignTokens.Component.BarMarkerDp),
                ),
            )
            root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyFraction() }
        }

        fun setValue(fraction: Float, markerColor: Int) {
            applyGradient()
            this.fraction = fraction.coerceIn(0f, 1f)
            this.markerColor = markerColor
            applyFraction()
        }

        /**
         * The connecting face of the bar: a plain percent indicator in
         * one glowing theme color over a quiet track. No red to green
         * gradient here, that scale belongs to the cleanness score
         * alone. The glow is the fill's own shadow in the same color.
         */
        fun setProgress(fraction: Float, color: Int, trackColor: Int) {
            track.background = GradientDrawable().apply {
                cornerRadius = dp(5).toFloat()
                setColor(trackColor)
            }
            track.alpha = 1f
            fillView.background = GradientDrawable().apply {
                cornerRadius = dp(5).toFloat()
                setColor(color)
            }
            fillClip.elevation = dp(6).toFloat()
            fillClip.outlineAmbientShadowColor = color
            fillClip.outlineSpotShadowColor = color
            marker.elevation = dp(6).toFloat()
            marker.outlineAmbientShadowColor = color
            marker.outlineSpotShadowColor = color
            this.fraction = fraction.coerceIn(0f, 1f)
            this.markerColor = color
            applyFraction()
        }

        private fun applyGradient() {
            track.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors).apply {
                cornerRadius = dp(5).toFloat()
            }
            track.alpha = 0.22f
            fillView.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors).apply {
                cornerRadius = dp(5).toFloat()
            }
            fillClip.elevation = 0f
            marker.elevation = 0f
        }

        private fun applyFraction() {
            val w = root.width
            if (w <= 0) return
            val h = dp(DesignTokens.Component.BarHeightDp)
            // The fill keeps the bar's full width inside the clip, so
            // the gradient is clipped at the value, not stretched.
            fillView.layoutParams = FrameLayout.LayoutParams(w, h)
            fillClip.layoutParams = FrameLayout.LayoutParams((w * fraction).toInt(), h)
            marker.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(markerColor)
                setStroke(dp(2), palette.surfaceContainer)
            }
            val markerSize = dp(DesignTokens.Component.BarMarkerDp)
            marker.layoutParams = (marker.layoutParams as FrameLayout.LayoutParams).apply {
                leftMargin = ((w * fraction).toInt() - markerSize / 2).coerceIn(0, w - markerSize)
                topMargin = (h - markerSize) / 2
            }
        }
    }

    // -------------------------------------------------------------- refresh

    private fun refresh() {
        val phase = Engine.phase
        // Windscribe copy: handleConnectionHapticFeedback drops the
        // first state and plays LongPress when the state lands on
        // Connected or Disconnected. Named adaptation: WayOut phases
        // CONNECTED and OFF are those two states. Named adaptation,
        // user order 2026-12-12: one platform step stronger than
        // Windscribe LongPress, CONFIRM on API 30+, LONG_PRESS below.
        val previousHapticPhase = lastHapticPhase
        if (previousHapticPhase != null && phase != previousHapticPhase &&
            (phase == Engine.Phase.CONNECTED || phase == Engine.Phase.OFF) &&
            ::heroKey.isInitialized
        ) {
            heroKey.performHapticFeedback(
                if (android.os.Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
                else HapticFeedbackConstants.LONG_PRESS
            )
        }
        lastHapticPhase = phase
        val connected = phase == Engine.Phase.CONNECTED
        val connecting = phase == Engine.Phase.ENTRY || phase == Engine.Phase.LIST ||
            phase == Engine.Phase.TESTING || phase == Engine.Phase.PROVING
        val failed = phase == Engine.Phase.FAILED
        // The status line narrates the engine's current action at all
        // times; it is hidden only while Off.
        statusView.text = Engine.displayStatus
        statusRow.visibility = if (phase == Engine.Phase.OFF) View.GONE else View.VISIBLE
        // The traffic widget lives only while connected, the one
        // state where the stats samples exist. Sampling stops with
        // the service stats thread on disconnect; here a fresh
        // sample sequence adds exactly one graph point.
        if (::trafficCard.isInitialized) {
            trafficCard.visibility = if (connected) View.VISIBLE else View.GONE
            if (connected) {
                if (Engine.trafficDownRate.isNotEmpty()) {
                    trafficDownView.text = Engine.trafficDownRate.removePrefix("↓ ").trim()
                    trafficUpView.text = Engine.trafficUpRate.removePrefix("↑ ").trim()
                    trafficTotalView.text =
                        "Total  ${Engine.trafficDownTotal}   ${Engine.trafficUpTotal}"
                }
                val seq = Engine.trafficSampleSeq
                if (seq != trafficLastSeq) {
                    trafficLastSeq = seq
                    trafficGraph.addSample(Engine.trafficDownBps, Engine.trafficUpBps)
                    val (peak, unit) = formatRate(trafficGraph.peakBps())
                    trafficPeakView.text = if (trafficGraph.peakBps() > 0) "$peak $unit" else ""
                }
            } else if (trafficLastSeq != -1L) {
                trafficLastSeq = -1L
                trafficGraph.clear()
                trafficPeakView.text = ""
            }
        }
        // The notification note lives only while connecting or
        // connected with the permission denied (issue 2).
        if (::notifNote.isInitialized) {
            notifNote.visibility =
                if ((connecting || connected) && !notificationsGranted()) View.VISIBLE else View.GONE
        }
        updateOpenHistorySheet()
        updateRings()
        // Instant decor: the key paints the optimistic phase from the
        // press until the engine phase agrees with it. Agreement for
        // a connect press is any live phase, for a disconnect press
        // OFF or FAILED. A lapsed window hands paint back to truth.
        val optimistic = optimisticPhase
        if (optimistic != null) {
            val caughtUp = when (optimistic) {
                Engine.Phase.OFF -> phase == Engine.Phase.OFF || phase == Engine.Phase.FAILED
                else -> phase != Engine.Phase.OFF && phase != Engine.Phase.FAILED
            }
            if (caughtUp || android.os.SystemClock.elapsedRealtime() - optimisticAtMs > 10_000L) {
                optimisticPhase = null
            }
        }
        val heroPhase = optimisticPhase ?: phase
        val heroConnected = heroPhase == Engine.Phase.CONNECTED
        val heroConnecting = heroPhase == Engine.Phase.ENTRY || heroPhase == Engine.Phase.LIST ||
            heroPhase == Engine.Phase.TESTING || heroPhase == Engine.Phase.PROVING
        val heroFailed = heroPhase == Engine.Phase.FAILED
        // The hero key is the M3 primary filled control in every state;
        // the state reads from the ring, the halo and the glow: a
        // luminous primary ring when connected, the determinate connect
        // arc while connecting, an error ring after a failure, a quiet
        // outlineVariant hairline while off.
        when {
            heroConnected -> {
                heroKey.setLabel("Disconnect")
                heroKey.contentDescription = "Disconnect"
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.primary, palette.outlineVariant, HeroKeyView.RingMode.STEADY, animate = true,
                )
                setGlow(palette.connectedGreen, animate = true)
            }
            heroConnecting -> {
                // The key reads the action it now offers, instantly:
                // a connect press reads Disconnect while connecting.
                heroKey.setLabel("Disconnect")
                heroKey.contentDescription = "Connecting. Tap to disconnect."
                // No progress ring around the key while connecting:
                // the dedicated gauge carries the percent now. The
                // ring stays steady, the glow breathes.
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.primary, palette.outlineVariant, HeroKeyView.RingMode.STEADY, animate = true,
                )
                setGlow(palette.primary, animate = true)
            }
            heroFailed -> {
                heroKey.setLabel("Connect")
                heroKey.contentDescription = "Connect"
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.error, palette.outlineVariant, HeroKeyView.RingMode.STEADY, animate = true,
                )
                setGlow(palette.error, animate = true)
            }
            else -> {
                heroKey.setLabel("Connect")
                heroKey.contentDescription = "Connect"
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.outlineVariant, palette.outlineVariant, HeroKeyView.RingMode.HAIRLINE, animate = true,
                )
                setGlow(palette.outlineVariant, animate = true)
            }
        }
        // The status rectangle, one state at a time.
        if (!(connected && Engine.exitIp.isNotEmpty())) {
            starView.visibility = View.GONE
            pinView.visibility = View.GONE
        }
        when {
            connected && Engine.exitIp.isNotEmpty() -> {
                starView.visibility = View.VISIBLE
                pinView.visibility = View.VISIBLE
                starView.setColorFilter(
                    if (Engine.activeStarred(this)) palette.primary else palette.onSurfaceVariant,
                )
                starView.alpha = if (Engine.activeStarred(this)) 1f else 0.45f
                pinView.setColorFilter(
                    if (Engine.activePinned(this)) palette.primary else palette.onSurfaceVariant,
                )
                pinView.alpha = if (Engine.activePinned(this)) 1f else 0.45f
                line1View.text = if (Engine.exitCountry.isEmpty()) {
                    "Connected \u00b7 country unknown"
                } else {
                    "${Countries.flagOf(Engine.exitCountry)} ${Countries.nameOf(Engine.exitCountry)}".trim()
                }
                line1View.setTextColor(palette.onSurface)
                // Line 2's latency follows the heartbeat: Engine.pingMs
                // is written on every beat pass, and the number tweens
                // to each new measurement instead of snapping.
                liveDot.visibility = View.VISIBLE
                val target = Engine.pingMs
                if (target > 0 && target != pingTarget) {
                    // A new heartbeat measurement landed on line 2:
                    // the live dot pulses once for it.
                    pulseDot()
                    pingTarget = target
                    val from = if (pingShown > 0) pingShown else target
                    pingAnimator?.cancel()
                    if (from == target || !ValueAnimator.areAnimatorsEnabled()) {
                        pingShown = target
                        pingAnimator = null
                    } else {
                        pingAnimator = ValueAnimator.ofFloat(from.toFloat(), target.toFloat()).apply {
                            duration = DesignTokens.Component.GlowFadeMs
                            interpolator = DecelerateInterpolator()
                            addUpdateListener { animator ->
                                pingShown = (animator.animatedValue as Float).roundToLong()
                                line2View.text = composeLine2()
                            }
                            start()
                        }
                    }
                }
                line2View.text = composeLine2()
                renderGauge()
            }
            connected -> {
                // Connected with exit fields momentarily cleared
                // during a switch proof: shows the live status
                // and heartbeat latency rather than a bare
                // Connected over an empty line. Initial CONNECTED
                // itself waits for TUN plus proof (slice 3).
                line1View.text = Engine.displayStatus
                line1View.setTextColor(palette.onSurface)
                liveDot.visibility = if (Engine.pingMs > 0) View.VISIBLE else View.GONE
                line2View.text = if (Engine.pingMs > 0) "${Engine.pingMs} ms" else ""
                renderGauge()
            }
            connecting -> {
                stopPingTween()
                liveDot.visibility = View.GONE
                val selected = Countries.of(Engine.selectedCountryCode)
                line1View.text = when {
                    Engine.selectedCountryCode == Engine.SAVED_CODE -> "Saved exits"
                    selected != null -> "${selected.flag} ${selected.name}"
                    Engine.selectedCountryCode.isNullOrEmpty() -> "Automatic"
                    subscriptionLabel() != null -> subscriptionLabel()!!
                    // A saved code the list no longer offers is shown
                    // as itself, never dressed up as Automatic.
                    else -> Engine.selectedCountryCode!!
                }
                line1View.setTextColor(palette.onSurface)
                renderConnectGauge()
            }
            failed -> {
                stopPingTween()
                liveDot.visibility = View.GONE
                line1View.text = Engine.statusLine
                line1View.setTextColor(palette.error)
                line2View.text = ""
                dimGauge()
            }
            else -> {
                stopPingTween()
                liveDot.visibility = View.GONE
                line1View.text = "Not connected"
                line1View.setTextColor(palette.onSurfaceVariant)
                line2View.text = ""
                dimGauge()
            }
        }
        // Next exit pill: live only while connected.
        if (::nextExitButton.isInitialized) {
            nextExitButton.isEnabled = connected
            nextExitButton.alpha = if (connected) 1f else 0.45f
        }
        // Country card.
        val selected = Countries.of(Engine.selectedCountryCode)
        countryValueView.text = when {
            Engine.selectedCountryCode == Engine.SAVED_CODE -> "Saved exits"
            selected != null -> "${selected.flag} ${selected.name}"
            Engine.selectedCountryCode.isNullOrEmpty() -> "Automatic \u00b7 checked first"
            subscriptionLabel() != null -> subscriptionLabel()!!
            else -> Engine.selectedCountryCode!!
        }
    }

    private fun stopPingTween() {
        pingAnimator?.cancel()
        pingAnimator = null
        pingTarget = -1
        pingShown = -1
    }

    /** Line 2 while connected: the exit IP and the latency as currently displayed (it tweens). */
    private fun composeLine2(): String =
        if (pingShown > 0) "${Engine.exitIp} · $pingShown ms" else Engine.exitIp

    /**
     * Line 2 and 3 while connecting: the connect percent, and the
     * gauge as its indicator, filled in the theme's primary with its
     * glow. The displayed percent tweens up to the phase floor the
     * moment a phase lands, then creeps toward that phase's ceiling
     * over a long decelerating run, so a minute-long entry hunt still
     * moves. It never passes the ceiling and never goes backward:
     * the next phase's floor takes over from wherever the creep got.
     */
    private fun renderConnectGauge() {
        val floor = Engine.connectPercent.toFloat()
        val ceiling = when (Engine.phase) {
            Engine.Phase.ENTRY -> 29f
            Engine.Phase.LIST -> 44f
            Engine.Phase.TESTING -> 84f
            Engine.Phase.PROVING -> 99f
            else -> floor
        }
        if (connectShown < floor) connectShown = floor
        val target = maxOf(floor, ceiling)
        if (target != connectTarget) {
            connectTarget = target
            connectAnimator?.cancel()
            val from = connectShown
            if (from >= target || !ValueAnimator.areAnimatorsEnabled()) {
                connectShown = target
                connectAnimator = null
            } else {
                // The creep: the wider the remaining range, the longer
                // the run, easing out so it slows as it nears the
                // ceiling instead of arriving and sitting still.
                val durationMs = ((target - from) * 4000f).toLong().coerceIn(600L, 120_000L)
                connectAnimator = ValueAnimator.ofFloat(from, target).apply {
                    duration = durationMs
                    interpolator = DecelerateInterpolator(1.6f)
                    addUpdateListener { animator ->
                        connectShown = animator.animatedValue as Float
                        paintConnectGauge()
                    }
                    start()
                }
            }
        }
        paintConnectGauge()
    }

    private fun paintConnectGauge() {
        val percent = connectShown.toInt().coerceIn(0, 100)
        // The percent lives beside the bar on line 3 alone. Line 2
        // carried it too and the card showed it twice (2026-12-11).
        line2View.text = ""
        line3Row.alpha = 1f
        percentView.text = "$percent%"
        percentView.setTextColor(palette.primary)
        levelView.text = ""
        gaugeBar.setProgress(connectShown / 100f, palette.primary, palette.surfaceContainerHigh)
    }

    private fun stopConnectGauge() {
        connectAnimator?.cancel()
        connectAnimator = null
        connectTarget = -1f
        connectShown = 0f
    }

    /** Line 3 while connected: the cleanness percent, its level word, and the bar. */
    private fun renderGauge() {
        stopConnectGauge()
        val percent = Engine.cleanPercent
        line3Row.alpha = 1f
        if (percent >= 0) {
            percentView.text = "$percent%"
            percentView.setTextColor(palette.onSurface)
            levelView.text = when (Engine.cleanLevel) {
                "LOW" -> "Low risk"
                "MEDIUM" -> "Medium risk"
                "HIGH" -> "High risk"
                "VERY_HIGH" -> "Very high risk"
                else -> ""
            }
            gaugeBar.setValue(percent / 100f, Cleanness.scoreColor(100 - percent))
        } else {
            percentView.text = ""
            percentView.setTextColor(palette.onSurfaceVariant)
            levelView.text = "Not scored yet"
            gaugeBar.setValue(0f, palette.outlineVariant)
        }
    }

    /** Line 3 dormant: no numbers, the bar an empty dimmed track. */
    private fun dimGauge() {
        stopConnectGauge()
        line3Row.alpha = 0.45f
        percentView.text = ""
        levelView.text = ""
        gaugeBar.setValue(0f, palette.outlineVariant)
    }

    // ---------------------------------------------------------------- sheets

    /**
     * An M3 modal bottom sheet session (item 5): a full-window dialog
     * whose scrim is a real view, so the scrim fade, the sheet's rise
     * and the drag all run on the app's own animators, in sync.
     *
     * Enter: the sheet rises from below with the emphasized-decelerate
     * curve while the scrim fades to its 32% on the same duration.
     * Exit: EVERY dismissal goes through [dismiss] (drag release past
     * the threshold or a downward flick, scrim tap, back press, a
     * selection, a button): the sheet slides down with the
     * emphasized-accelerate curve, the scrim fades with it, and the
     * dialog is dismissed only when the animation completes. There is
     * no instant-vanish path; the dialog is not cancelable by the
     * framework at all, so nothing can bypass the animation.
     *
     * Drag: the grab zone is the sheet's top 48dp (the M3 handle sits
     * in it). The sheet follows the finger 1:1 from the first pixel:
     * translation is set from the raw Y delta on every MOVE, with no
     * touch slop and no dead zone. Release past 25% of the sheet
     * height, or a downward flick, exits from the dragged position
     * (a flick keeps its velocity as the exit's duration); below the
     * threshold the sheet springs back with the emphasized-decelerate
     * curve. With the system animator scale at 0, sheets appear and
     * disappear instantly, as the reduced-motion rule requires.
     */
    @Suppress("DEPRECATION")
    private inner class SheetSession(
        heightFraction: Float = DesignTokens.Component.SheetMaxFraction,
        // Dragging the handle up grows the sheet to this fraction
        // of the screen height (user order, 2026-12-12, for the
        // country and status menus); equal to the opening fraction
        // the sheet does not grow, as before.
        growToFraction: Float = heightFraction,
    ) {
        private val dialog: Dialog
        private val scrim: View
        val sheet: LinearLayout
        /** Fires once when dismissal begins, from every dismissal path. */
        var onDismissed: (() -> Unit)? = null
        private val sheetHeightPx: Int =
            (resources.displayMetrics.heightPixels * heightFraction).toInt()
        private val maxHeightPx: Int =
            (resources.displayMetrics.heightPixels * growToFraction).toInt()
                .coerceAtLeast(sheetHeightPx)
        /** The sheet's live height: the opening height, or grown toward [maxHeightPx] by the handle. */
        private var currentHeightPx: Int = sheetHeightPx
        /** The card's bottom margin: the exit travel clears height plus margin. */
        private val bottomMarginPx: Int = dp(16)
        /** Exit travel at the live height, so a grown sheet still clears the screen. */
        private val travelPx: Int get() = currentHeightPx + bottomMarginPx
        private var dismissing = false
        private var sheetAnimator: ValueAnimator? = null
        private var animGen = 0
        private var dragStartRawY = 0f
        private var dragStartTranslation = 0f
        private var dragStartHeightPx = sheetHeightPx
        private var velocityTracker: VelocityTracker? = null

        init {
            val root = FrameLayout(this@MainActivity)
            scrim = View(this@MainActivity).apply {
                setBackgroundColor(palette.scrim)
                alpha = 0f
                // The whole non-sheet area dismisses on touch, the top
                // strip included: the dialog window covers the full
                // screen (see the window flags below) and this handler
                // sits on all of it. A touch listener on ACTION_DOWN,
                // not a click listener, so nothing in the area is dead.
                setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) dismiss()
                    true
                }
            }
            root.addView(
                scrim,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            sheet = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                val pad = DesignTokens.Component.SheetPaddingDp
                setPadding(dp(pad), 0, dp(pad), dp(DesignTokens.Space.S2))
                // Edge to edge left and right (user order
                // 2026-12-12): no side margins, top corners rounded,
                // bottom corners square against the screen edges.
                // Inner padding above keeps row content readable.
                // Settings keeps its side padding: it is the
                // CenterPanelSession below, not this sheet.
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    val r = dp(DesignTokens.Radius.SheetTop).toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                    setColor(palette.surfaceContainerLow)
                }
                elevation = dp(8).toFloat()
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(
                            0, 0, view.width, view.height,
                            dp(DesignTokens.Radius.SheetTop).toFloat(),
                        )
                    }
                }
                clipToOutline = true
                // Parked below the window until show() animates it in.
                translationY = travelPx.toFloat()
            }
            root.addView(
                sheet,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    sheetHeightPx,
                ).apply {
                    gravity = Gravity.BOTTOM
                    // Edge to edge: no side margins. The bottom
                    // margin stays, so the sheet still floats above
                    // the navigation area.
                    leftMargin = 0
                    rightMargin = 0
                    bottomMargin = bottomMarginPx
                },
            )
            // No top edge border line (user order 2026-12-12):
            // the sheet edge is clean, the handle below stays.
            // The drag zone: the M3 handle (32dp, outlineVariant)
            // centered in the top 48dp, all of it grabbable.
            val dragZone = FrameLayout(this@MainActivity)
            val handle = View(this@MainActivity).apply {
                background = rounded(
                    palette.outlineVariant,
                    DesignTokens.Component.HandleHeightDp / 2,
                )
            }
            dragZone.addView(
                handle,
                FrameLayout.LayoutParams(
                    dp(DesignTokens.Component.HandleWidthDp),
                    dp(DesignTokens.Component.HandleHeightDp),
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
                    topMargin = dp(DesignTokens.Space.S1)
                },
            )
            dragZone.setOnTouchListener { _, event -> onDragTouch(event) }
            sheet.addView(
                dragZone,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(DesignTokens.Component.DragZoneDp),
                ),
            )
            dialog = Dialog(this@MainActivity)
            dialog.setContentView(root)
            // Not framework-cancelable: back and outside touches reach
            // the animated exit through our own handlers, never an
            // instant framework dismiss.
            dialog.setCancelable(false)
            dialog.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss()
                    true
                } else {
                    false
                }
            }
            dialog.window?.apply {
                setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                )
                setBackgroundDrawableResource(android.R.color.transparent)
                // The scrim is ours; the window adds no dim of its own.
                setDimAmount(0f)
                // The window covers the full screen including the
                // status bar area, so the scrim (and its dismiss touch)
                // reaches the top strip over the app header too.
                addFlags(
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
                )
                statusBarColor = Color.TRANSPARENT
                navigationBarColor = Color.TRANSPARENT
                decorView.systemUiVisibility =
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }
        }

        fun show() {
            dialog.show()
            if (!ValueAnimator.areAnimatorsEnabled()) {
                sheet.translationY = 0f
                scrim.alpha = DesignTokens.ScrimAlpha
                return
            }
            animateSheet(
                0f,
                DesignTokens.Motion.SheetEnterMs,
                DesignTokens.Motion.emphasizedDecelerate(),
                onEnd = null,
            )
        }

        /** The one and only way a sheet leaves. Safe to call twice. */
        fun dismiss() = dismiss(0f)

        /**
         * The exit, shared by every dismissal path. It always starts
         * at the sheet's exact current translation: nothing resets the
         * position at release, nothing re-lays out. When the release
         * carries a tracked finger velocity, the duration is derived
         * from it (a decelerate curve's initial slope is twice its
         * average, so 2 x remaining / velocity leaves the finger at
         * the finger's own speed) and the curve starts fast: the sheet
         * continues the motion the finger had, instead of stopping
         * and restarting, which was the visible hiccup at lift.
         */
        private fun dismiss(velocityY: Float) {
            if (dismissing || !dialog.isShowing) return
            dismissing = true
            onDismissed?.invoke()
            if (!ValueAnimator.areAnimatorsEnabled()) {
                dialog.dismiss()
                return
            }
            val remaining = (travelPx - sheet.translationY).coerceAtLeast(0f)
            if (velocityY > 1f) {
                val byVelocity = (2f * remaining / velocityY * 1000f).toLong()
                animateSheet(
                    travelPx.toFloat(),
                    byVelocity.coerceIn(80L, 500L),
                    DecelerateInterpolator(),
                    onEnd = { dialog.dismiss() },
                )
            } else {
                val scaled = (DesignTokens.Motion.SheetExitMs *
                    (remaining / travelPx).coerceIn(0f, 1f)).toLong()
                animateSheet(
                    travelPx.toFloat(),
                    scaled.coerceAtLeast(80L),
                    DesignTokens.Motion.emphasizedAccelerate(),
                    onEnd = { dialog.dismiss() },
                )
            }
        }

        /**
         * The spring back to rest after a short drag, continuing at
         * the finger's velocity the same way. Rest is a height as
         * well as a translation now: the opening height, or the
         * grown height when the drag carried the sheet nearer it.
         */
        private fun springBack(velocityY: Float, targetHeightPx: Int = sheetHeightPx) {
            if (!ValueAnimator.areAnimatorsEnabled()) {
                sheet.translationY = 0f
                setSheetHeight(targetHeightPx)
                scrim.alpha = DesignTokens.ScrimAlpha
                return
            }
            val distance = maxOf(
                sheet.translationY.coerceAtLeast(0f),
                kotlin.math.abs(currentHeightPx - targetHeightPx).toFloat(),
            )
            // Finger speed toward the rest being sprung to: up for
            // growth and for a pulled-down sheet returning, down
            // for a grown sheet shrinking.
            val towardTarget = when {
                targetHeightPx > currentHeightPx -> -velocityY
                targetHeightPx < currentHeightPx -> velocityY
                else -> -velocityY
            }
            val duration = if (towardTarget > 1f) {
                (2f * distance / towardTarget * 1000f).toLong()
                    .coerceIn(80L, DesignTokens.Motion.SpringBackMs)
            } else {
                (DesignTokens.Motion.SpringBackMs *
                    (distance / sheetHeightPx).coerceIn(0f, 1f)).toLong().coerceAtLeast(80L)
            }
            animateSheet(
                0f,
                duration,
                DecelerateInterpolator(),
                toHeightPx = targetHeightPx,
                onEnd = null,
            )
        }

        /** The live height, applied to the bottom-anchored card so its top edge moves and the scroll inside takes the room. */
        private fun setSheetHeight(heightPx: Int) {
            if (heightPx == currentHeightPx) return
            currentHeightPx = heightPx
            sheet.layoutParams = sheet.layoutParams.apply { height = heightPx }
        }

        /**
         * Animates the sheet from its current translation to [toY],
         * the scrim fading in proportion. A generation counter keeps a
         * cancelled animator's end callback from firing a stale
         * completion.
         */
        private fun animateSheet(
            toY: Float,
            durationMs: Long,
            interpolator: Interpolator,
            toHeightPx: Int = currentHeightPx,
            onEnd: (() -> Unit)?,
        ) {
            val gen = ++animGen
            sheetAnimator?.cancel()
            val fromY = sheet.translationY
            val fromHeightPx = currentHeightPx
            sheetAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs
                this.interpolator = interpolator
                addUpdateListener { animator ->
                    val fraction = animator.animatedValue as Float
                    val y = fromY + (toY - fromY) * fraction
                    sheet.translationY = y
                    setSheetHeight(
                        (fromHeightPx + (toHeightPx - fromHeightPx) * fraction).roundToInt(),
                    )
                    scrim.alpha = DesignTokens.ScrimAlpha *
                        (1f - (y / travelPx).coerceIn(0f, 1f))
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (gen == animGen) onEnd?.invoke()
                    }
                })
                start()
            }
        }

        private fun onDragTouch(event: MotionEvent): Boolean {
            // A sheet on its way out takes no new drags.
            if (dismissing) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Grabbing mid-animation (a rise, a spring-back)
                    // takes over from the current position, seamlessly.
                    animGen++
                    sheetAnimator?.cancel()
                    sheetAnimator = null
                    dragStartRawY = event.rawY
                    dragStartTranslation = sheet.translationY
                    dragStartHeightPx = currentHeightPx
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    // 1:1 from the first pixel, no slop, no dead
                    // zone, both directions on one lift value: how
                    // far the top edge sits above the opening rest.
                    // Positive lift is growth (height toward the
                    // grown fraction, translation at rest); negative
                    // lift is the old downward drag (opening height,
                    // translation following the finger). Dragging a
                    // grown sheet down therefore shrinks it first,
                    // then pulls it toward closing, one motion.
                    val liftStart = (dragStartHeightPx - sheetHeightPx) - dragStartTranslation
                    val lift = liftStart - (event.rawY - dragStartRawY)
                    if (lift >= 0f) {
                        setSheetHeight(
                            sheetHeightPx + lift.roundToInt()
                                .coerceAtMost(maxHeightPx - sheetHeightPx),
                        )
                        sheet.translationY = 0f
                    } else {
                        setSheetHeight(sheetHeightPx)
                        sheet.translationY = -lift
                    }
                    scrim.alpha = DesignTokens.ScrimAlpha *
                        (1f - (sheet.translationY / travelPx).coerceIn(0f, 1f))
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    var velocityY = 0f
                    velocityTracker?.let { tracker ->
                        tracker.addMovement(event)
                        tracker.computeCurrentVelocity(1000)
                        velocityY = tracker.yVelocity
                        tracker.recycle()
                    }
                    velocityTracker = null
                    // The release hands the exact lift position and the
                    // tracked velocity to the one exit / spring path:
                    // no reset of translation, no re-layout at lift.
                    settleRelease(velocityY)
                }
            }
            return true
        }

        /**
         * Release settle, shared by handle drag and nested scroll:
         * Material BottomSheetBehavior logic copied as a named
         * adaptation into this custom session (no Material
         * dependency in the project). Half-expanded is the
         * default fraction, expanded is the maximum fraction.
         * A downward flick retracts a grown sheet to default,
         * the same flick at default closes; an upward flick
         * expands; otherwise settle at the nearer rest height,
         * continuing at the finger velocity through springBack.
         */
        fun settleRelease(velocityY: Float) {
            if (dismissing) return
            val flickPxPerSec = dp(400).toFloat()
            val grown = currentHeightPx > sheetHeightPx
            when {
                sheet.translationY > sheetHeightPx * 0.25f -> dismiss(velocityY)
                velocityY > flickPxPerSec && grown ->
                    springBack(velocityY, sheetHeightPx)
                velocityY > flickPxPerSec -> dismiss(velocityY)
                velocityY < -flickPxPerSec && maxHeightPx > sheetHeightPx ->
                    springBack(velocityY, maxHeightPx)
                grown && currentHeightPx - sheetHeightPx >
                    (maxHeightPx - sheetHeightPx) / 2 ->
                    springBack(velocityY, maxHeightPx)
                else -> springBack(velocityY, sheetHeightPx)
            }
        }

        /**
         * Nested pre-scroll gate, BottomSheetBehavior copy:
         * upward scroll is consumed to expand the sheet before
         * content scrolls; downward scroll is consumed only
         * once content is at its top, retracting the sheet to
         * default and then toward close. Handle or not, the
         * sheet moves first in both directions.
         */
        fun shouldConsumeNested(up: Boolean, contentScrollY: Int): Boolean {
            if (dismissing || maxHeightPx <= sheetHeightPx) return false
            return if (up) {
                sheet.translationY > 0f || currentHeightPx < maxHeightPx
            } else {
                contentScrollY <= 0
            }
        }

        /**
         * Applies one nested scroll delta to the sheet, 1:1.
         * Positive delta is finger up: undo any downward
         * translation first, then grow toward maximum, and
         * return the leftover for content scrolling. Negative
         * delta is finger down at content top: shrink toward
         * default first, leftover pulls toward close. All
         * downward delta is consumed, leftover is zero.
         */
        fun applyNestedDelta(deltaPx: Float): Int {
            animGen++
            sheetAnimator?.cancel()
            sheetAnimator = null
            var remaining = deltaPx
            if (remaining > 0f) {
                val undo = minOf(sheet.translationY, remaining)
                sheet.translationY -= undo
                remaining -= undo
                val grow = minOf((maxHeightPx - currentHeightPx).toFloat(), remaining)
                if (grow > 0f) setSheetHeight(currentHeightPx + grow.roundToInt())
                remaining -= grow
            } else if (remaining < 0f) {
                var magnitude = -remaining
                val shrink = minOf((currentHeightPx - sheetHeightPx).toFloat(), magnitude)
                if (shrink > 0f) setSheetHeight(currentHeightPx - shrink.roundToInt())
                magnitude -= shrink
                sheet.translationY += magnitude
                remaining = 0f
            }
            scrim.alpha = DesignTokens.ScrimAlpha *
                (1f - (sheet.translationY / travelPx).coerceIn(0f, 1f))
            return remaining.roundToInt()
        }

        /** True once the sheet sits at its maximum height. */
        val nestedAtMax: Boolean get() = currentHeightPx >= maxHeightPx
    }

    /**
     * The menus' scrolling content with BottomSheetBehavior
     * nested pre-scroll, copied logic as a named adaptation:
     * dispatch watches every touch, and once a drag passes
     * touch slop in a direction the sheet must consume first
     * (up while below maximum, down at content top), it
     * cancels the child, takes the gesture over, feeds deltas
     * to the sheet 1:1, and hands any upward leftover past
     * maximum to content scrolling in the same gesture.
     * Release settles by velocity through the session; an
     * upward flick already at maximum flings the content.
     * Taps and content scrolling the sheet does not consume
     * pass through untouched, so rows stay clickable.
     */
    private inner class SheetScrollView(
        private val session: SheetSession,
    ) : ScrollView(this@MainActivity) {
        private var downRawY = 0f
        private var lastRawY = 0f
        private var takingOver = false
        private var tracker: VelocityTracker? = null
        private val slopPx: Int =
            android.view.ViewConfiguration.get(this@MainActivity).scaledTouchSlop

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawY = event.rawY
                    lastRawY = event.rawY
                    takingOver = false
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    return super.dispatchTouchEvent(event)
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    val dy = lastRawY - event.rawY
                    lastRawY = event.rawY
                    if (!takingOver) {
                        val total = downRawY - event.rawY
                        if (kotlin.math.abs(total) > slopPx &&
                            session.shouldConsumeNested(total > 0f, scrollY)
                        ) {
                            takingOver = true
                            val cancel = MotionEvent.obtain(event).apply {
                                action = MotionEvent.ACTION_CANCEL
                            }
                            super.dispatchTouchEvent(cancel)
                            cancel.recycle()
                            val first = total - kotlin.math.sign(total) * slopPx
                            val leftover = session.applyNestedDelta(first)
                            if (leftover > 0) scrollBy(0, leftover)
                            return true
                        }
                        return super.dispatchTouchEvent(event)
                    }
                    val leftover = session.applyNestedDelta(dy)
                    if (leftover > 0) scrollBy(0, leftover)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    var velocityY = 0f
                    tracker?.let {
                        it.addMovement(event)
                        it.computeCurrentVelocity(1000)
                        velocityY = it.yVelocity
                        it.recycle()
                    }
                    tracker = null
                    if (!takingOver) return super.dispatchTouchEvent(event)
                    takingOver = false
                    if (event.actionMasked == MotionEvent.ACTION_UP &&
                        session.nestedAtMax && velocityY < -dp(400)
                    ) {
                        // Already expanded: the flick belongs to
                        // the content, standard nested pre-fling.
                        fling((-velocityY).roundToInt())
                    } else {
                        session.settleRelease(velocityY)
                    }
                    return true
                }
                else -> return super.dispatchTouchEvent(event)
            }
        }
    }

    /**
     * A centered panel session: the sheets' sibling that does not rise
     * from the bottom (user ruling, 2026-12-10, for Settings). Same
     * chrome as a SheetSession (own scrim view, a surfaceContainerLow
     * card at the sheet radius with the lit top edge, a full-screen
     * dialog the framework cannot cancel), but the card sits centered
     * and enters with a fade, a slight scale up from 0.96 and a short
     * rise; every dismissal (scrim tap, back press, programmatic)
     * reverses the same animation. No handle, no drag, no swipe: the
     * panel can never be swept away. A scrim tap is routed through
     * the same dismissal as the back press, which for the settings
     * panel means discard (see showSettingsPanel).
     */
    @Suppress("DEPRECATION")
    private inner class CenterPanelSession {
        private val dialog: Dialog
        private val scrim: View
        val panel: LinearLayout
        /** Fires once when dismissal begins, from every dismissal path. */
        var onDismissed: (() -> Unit)? = null
        private var dismissing = false
        private var panelAnimator: ValueAnimator? = null
        private var animGen = 0
        private var shownFraction = 0f
        private val risePx: Float = dp(8).toFloat()

        /** True once dismissal has begun; late callbacks check it before touching the panel's views. */
        val isDismissed: Boolean get() = dismissing

        init {
            val root = FrameLayout(this@MainActivity)
            scrim = View(this@MainActivity).apply {
                setBackgroundColor(palette.scrim)
                alpha = 0f
                // The whole non-panel area is a back hit on touch:
                // it takes the panel's one dismissal path, exactly
                // like the back press, never a save.
                setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) dismiss()
                    true
                }
            }
            root.addView(
                scrim,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            panel = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                // The panel owns every touch that lands on it. Without
                // this, a touch on a non-clickable area falls through
                // to the scrim and dismisses: sweeping across the
                // settings closed it, against the user's ruling.
                setOnTouchListener { _, _ -> true }
                val pad = DesignTokens.Component.SheetPaddingDp
                setPadding(dp(pad), 0, dp(pad), dp(pad))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(DesignTokens.Radius.SheetTop).toFloat()
                    setColor(palette.surfaceContainerLow)
                }
                elevation = dp(8).toFloat()
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(
                            0, 0, view.width, view.height,
                            dp(DesignTokens.Radius.SheetTop).toFloat(),
                        )
                    }
                }
                clipToOutline = true
                // Parked faded and slightly small and low until show()
                // animates it in.
                alpha = 0f
                scaleX = 0.96f
                scaleY = 0.96f
                translationY = risePx
            }
            root.addView(
                panel,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    gravity = Gravity.CENTER
                    // The sheets' side margin: 5% of the screen width
                    // on each side.
                    val side = (resources.displayMetrics.widthPixels * 0.05f).toInt()
                    leftMargin = side
                    rightMargin = side
                },
            )
            // No top edge border line (user order 2026-12-12):
            // the sheet edge is clean, the handle below stays.
            // The top spacing a sheet's drag zone would have given.
            panel.addView(
                View(this@MainActivity),
                LinearLayout.LayoutParams(1, dp(DesignTokens.Space.S3)),
            )
            dialog = Dialog(this@MainActivity)
            dialog.setContentView(root)
            // Not framework-cancelable, and no framework
            // cancel-on-touch-outside either: back reaches the
            // animated exit through our own handler, and an outside
            // tap lands on our scrim above, which takes the same
            // dismissal path. Nothing leaves instantly or by a route
            // the panel does not own.
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            dialog.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss()
                    true
                } else {
                    false
                }
            }
            dialog.window?.apply {
                setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                )
                setBackgroundDrawableResource(android.R.color.transparent)
                // The scrim is ours; the window adds no dim of its own.
                setDimAmount(0f)
                addFlags(
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
                )
                statusBarColor = Color.TRANSPARENT
                navigationBarColor = Color.TRANSPARENT
                decorView.systemUiVisibility =
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }
        }

        fun show() {
            dialog.show()
            if (!ValueAnimator.areAnimatorsEnabled()) {
                applyFraction(1f)
                return
            }
            animatePanel(
                1f,
                DesignTokens.Motion.SheetEnterMs,
                DesignTokens.Motion.emphasizedDecelerate(),
                onEnd = null,
            )
        }

        /** The one and only way the panel leaves. Safe to call twice. */
        fun dismiss() {
            if (dismissing || !dialog.isShowing) return
            dismissing = true
            onDismissed?.invoke()
            if (!ValueAnimator.areAnimatorsEnabled()) {
                runCatching { dialog.dismiss() }
                return
            }
            animatePanel(
                0f,
                DesignTokens.Motion.SheetExitMs,
                DesignTokens.Motion.emphasizedAccelerate(),
                // Guarded: if the activity was recreated under the
                // exit animation (theme change), the dialog window
                // is already gone and dismiss throws.
                onEnd = { runCatching { dialog.dismiss() } },
            )
        }

        /** Instant exit for theme-change recreation: no animation, no orphan window. */
        fun dismissNow() {
            if (dismissing) return
            dismissing = true
            panelAnimator?.cancel()
            onDismissed?.invoke()
            runCatching { dialog.dismiss() }
        }

        /** One animation fraction drives the scrim, the fade, the scale and the rise together. */
        private fun applyFraction(t: Float) {
            shownFraction = t
            scrim.alpha = DesignTokens.ScrimAlpha * t
            panel.alpha = t
            panel.scaleX = 0.96f + 0.04f * t
            panel.scaleY = 0.96f + 0.04f * t
            panel.translationY = risePx * (1f - t)
        }

        private fun animatePanel(
            toFraction: Float,
            durationMs: Long,
            interpolator: Interpolator,
            onEnd: (() -> Unit)?,
        ) {
            val gen = ++animGen
            panelAnimator?.cancel()
            val from = shownFraction
            // The duration scales to the distance, the way the sheet's
            // exit scales to its remaining travel.
            val scaled = (durationMs * kotlin.math.abs(toFraction - from)).toLong()
                .coerceIn(80L, durationMs)
            panelAnimator = ValueAnimator.ofFloat(from, toFraction).apply {
                duration = scaled
                this.interpolator = interpolator
                addUpdateListener { animator -> applyFraction(animator.animatedValue as Float) }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (gen == animGen) onEnd?.invoke()
                    }
                })
                start()
            }
        }
    }

    // ------------------------------------------------- share proxy panel

    /**
     * Share proxy sheet (user order 2026-12-12): the top button
     * opens the local network QR at once, with a plain guide.
     * Settings keeps the sharing switch, credentials and port.
     */
    private fun showShareProxyPanel() {
        val session = SheetSession(
            DesignTokens.Component.SheetDefaultFraction,
            DesignTokens.Component.SheetMaxFraction,
        )
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(sheetTitle("Share proxy"))

        val sharing = Engine.lanSharing(this)
        val address = Engine.lanShareAddress(this)
        val phase = Engine.phase
        val guide = when {
            !sharing -> "Sharing is off.\n" +
                "Turn on Share on local network in Settings, then reconnect."
            address == null -> "No local network found.\n" +
                "Join Wi-Fi or start your hotspot, then reopen this sheet."
            address.hotspot -> "1. Join this phone's hotspot.\n" +
                "2. Scan the QR with a proxy app.\n" +
                "3. Connect in that app."
            else -> "1. Join the same Wi-Fi as this phone.\n" +
                "2. Scan the QR with a proxy app.\n" +
                "3. Connect in that app."
        }
        val guideCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(palette.surfaceContainer, DesignTokens.Radius.Card + 8)
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        guideCard.addView(TextView(this).apply {
            text = guide
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
            setLineSpacing(0f, 1.3f)
        })
        if (sharing && address != null) {
            val status = when (phase) {
                Engine.Phase.CONNECTED -> "Ready to scan."
                Engine.Phase.OFF, Engine.Phase.FAILED ->
                    "WayOut is not connected. Connect first, then scan."
                else -> "WayOut is connecting. Wait for Connected, then scan."
            }
            guideCard.addView(TextView(this).apply {
                text = status
                textSize = DesignTokens.Type.Detail
                typeface = rajdhaniSemiBold
                setTextColor(
                    if (phase == Engine.Phase.CONNECTED) palette.connectedGreen
                    else palette.onSurfaceVariant,
                )
                setPadding(0, dp(10), 0, 0)
            })
        }
        content.addView(guideCard, topMarginParams())

        if (sharing && address != null) {
            val port = Engine.lanPort(this)
            val auth = Engine.lanAuthEnabled(this)
            val uri = Engine.lanShareUri(
                address.ip, port, auth,
                Engine.lanUsername(this), Engine.lanPassword(this),
            )
            val qrSize = minOf(pctW(0.68f), pctH(0.36f))
            content.addView(
                ImageView(this).apply {
                    contentDescription = "QR code for the local network proxy"
                    setImageBitmap(createQrBitmap(uri))
                    setPadding(
                        dp(DesignTokens.Space.S1), dp(DesignTokens.Space.S1),
                        dp(DesignTokens.Space.S1), dp(DesignTokens.Space.S1),
                    )
                    background = rounded(Color.WHITE, DesignTokens.Radius.Chip)
                },
                LinearLayout.LayoutParams(qrSize, qrSize).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = pctH(0.018f)
                },
            )
            content.addView(TextView(this).apply {
                text = (if (address.hotspot) "Hotspot gateway " else "") +
                    "${address.ip}:$port"
                textSize = DesignTokens.Type.Body
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setTextColor(palette.onSurface)
                setTextIsSelectable(true)
                setPadding(0, dp(DesignTokens.Space.S2), 0, 0)
            })
            content.addView(TextView(this).apply {
                text = uri
                textSize = DesignTokens.Type.Detail
                gravity = Gravity.CENTER
                setTextColor(palette.onSurfaceVariant)
                setTextIsSelectable(true)
                setPadding(dp(8), dp(4), dp(8), dp(8))
            })
            if (auth && Engine.lanUsername(this).isNotBlank() &&
                Engine.lanPassword(this).isNotBlank()
            ) {
                content.addView(TextView(this).apply {
                    text = "Username and password are inside the QR."
                    textSize = DesignTokens.Type.Detail
                    gravity = Gravity.CENTER
                    setTextColor(palette.onSurfaceVariant)
                    setPadding(0, 0, 0, dp(8))
                })
            }
        }
        finishSheet(session, content)
    }

    // ------------------------------------------------------- about panel

    private var updateChecking = false
    private var updateStatus: String? = null

    private fun openExternal(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    /** HWA About row shape adapted to Views: icon badge, title, subtitle, optional end view. */
    private fun aboutRow(
        iconRes: Int,
        title: String,
        subtitle: String,
        endView: View? = null,
        onClick: (() -> Unit)? = null,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            if (onClick != null) {
                background = RippleDrawable(
                    ColorStateList.valueOf(rippleOf(palette.onSurface)),
                    null,
                    rounded(Color.WHITE, DesignTokens.Radius.Card),
                )
                setOnClickListener { onClick() }
            }
        }
        row.addView(
            ImageView(this).apply {
                setImageResource(iconRes)
                setColorFilter(palette.onPrimaryContainer)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = rounded(palette.primaryContainer, DesignTokens.Radius.Card)
                contentDescription = null
            },
            LinearLayout.LayoutParams(dp(44), dp(44)),
        )
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniSemiBold
            setTextColor(palette.onSurface)
        })
        texts.addView(TextView(this).apply {
            text = subtitle
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
        })
        row.addView(
            texts,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(12) },
        )
        if (endView != null) row.addView(endView)
        return row
    }

    private fun aboutExternalIcon(): ImageView = ImageView(this).apply {
        setImageResource(R.drawable.ic_open_new)
        setColorFilter(palette.onSurfaceVariant)
        contentDescription = null
    }

    /**
     * About screen (user order 2026-12-12), HWA Converter About
     * copied and adapted to a WayOut sheet: explanation section,
     * then GitHub, Releases, Check for updates and the automatic
     * update check switch. Share log stays in settings.
     */
    private fun showAboutPanel() {
        val session = SheetSession(
            DesignTokens.Component.SheetDefaultFraction,
            DesignTokens.Component.SheetMaxFraction,
        )
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(sheetTitle("About"))
        content.addView(TextView(this).apply {
            text = "WayOut " + BuildConfig.VERSION_NAME
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(2), 0, 0)
        })

        val explanation = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(palette.surfaceContainer, DesignTokens.Radius.Card + 8)
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        explanation.addView(TextView(this).apply {
            text = "WayOut chains your configs through an Aether WARP " +
                "MASQUE entry, so traffic reaches the exit config " +
                "through the tunnel and never beside it. Pick a " +
                "country, a saved exit, your own subscription, or " +
                "let Automatic choose. The first config that answers " +
                "and proves its exit serves, spares stay ready, and " +
                "a stalled exit is switched without dropping the tunnel."
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
            setLineSpacing(0f, 1.25f)
        })
        content.addView(explanation, topMarginParams())

        val links = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(palette.surfaceContainer, DesignTokens.Radius.Card + 8)
            setPadding(0, dp(6), 0, dp(6))
        }
        links.addView(
            aboutRow(
                R.drawable.ic_code, "GitHub",
                "Source code, issues and the project page",
                aboutExternalIcon(),
            ) { openExternal(UpdateChecker.REPO_URL) },
        )
        links.addView(
            aboutRow(
                R.drawable.ic_download, "Releases",
                "Download the latest APKs",
                aboutExternalIcon(),
            ) { openExternal(UpdateChecker.RELEASES_URL) },
        )
        val checkRow = aboutRow(
            R.drawable.ic_system_update, "Check for updates",
            updateStatus ?: "Check GitHub for a newer version",
        ) { }
        // Keep a live handle on the subtitle the row built.
        val checkTexts = checkRow.getChildAt(1) as LinearLayout
        val builtSubtitle = checkTexts.getChildAt(1) as TextView
        checkRow.setOnClickListener { checkForUpdates(builtSubtitle) }
        links.addView(checkRow)

        val networkOff = UpdatePrefs.networkOff(this)
        val autoSwitch = paletteSwitch(
            UpdatePrefs.autoCheck(this) && !networkOff,
        ) { enabled -> UpdatePrefs.setAutoCheck(this, enabled) }
        autoSwitch.isEnabled = !networkOff
        links.addView(
            aboutRow(
                R.drawable.ic_autorenew, "Automatic update check",
                if (networkOff) {
                    "Off. GitHub could not be reached."
                } else {
                    "Check on launch for a newer version"
                },
                autoSwitch,
            ),
        )
        content.addView(links, topMarginParams())
        content.addView(TextView(this).apply {
            text = "Update checks talk only to GitHub. While connected " +
                "they ride the tunnel, never beside it."
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(dp(4), dp(14), dp(4), dp(8))
        })
        finishSheet(session, content)
    }

    /** HWA checkManually adapted: always runs, always reports back in the row. */
    private fun checkForUpdates(subtitle: TextView) {
        if (updateChecking) return
        updateChecking = true
        subtitle.text = "Checking..."
        Thread({
            val result = UpdateChecker.check(BuildConfig.VERSION_NAME)
            handler.post {
                updateChecking = false
                when (result) {
                    is UpdateCheckResult.Available -> {
                        UpdatePrefs.setNetworkOff(this, false)
                        updateStatus = "Version ${result.info.version} is available"
                        subtitle.text = updateStatus
                        showUpdateDialog(result.info)
                    }
                    UpdateCheckResult.UpToDate -> {
                        UpdatePrefs.setNetworkOff(this, false)
                        updateStatus = "You have the latest version"
                        subtitle.text = updateStatus
                    }
                    is UpdateCheckResult.Failed -> {
                        if (result.noNetwork) UpdatePrefs.setNetworkOff(this, true)
                        updateStatus = result.message
                        subtitle.text = result.message
                    }
                }
            }
        }, "wayout-update-check").apply { isDaemon = true }.start()
    }

    /** HWA maybeAutoCheck adapted: quiet launch check, postponed version stays quiet. */
    private fun maybeAutoUpdateCheck() {
        if (!UpdatePrefs.autoCheck(this) ||
            UpdatePrefs.networkOff(this) || updateChecking
        ) return
        updateChecking = true
        Thread({
            val result = UpdateChecker.check(BuildConfig.VERSION_NAME)
            handler.post {
                updateChecking = false
                when (result) {
                    is UpdateCheckResult.Available -> {
                        UpdatePrefs.setNetworkOff(this, false)
                        if (UpdatePrefs.dismissedVersion(this) != result.info.version) {
                            showUpdateDialog(result.info)
                        }
                    }
                    UpdateCheckResult.UpToDate ->
                        UpdatePrefs.setNetworkOff(this, false)
                    is UpdateCheckResult.Failed -> {
                        if (result.noNetwork) UpdatePrefs.setNetworkOff(this, true)
                    }
                }
            }
        }, "wayout-update-auto").apply { isDaemon = true }.start()
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        val session = SheetSession(
            DesignTokens.Component.SheetDefaultFraction,
            DesignTokens.Component.SheetMaxFraction,
        )
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(sheetTitle("Update available"))
        content.addView(TextView(this).apply {
            text = "WayOut ${info.version} is on GitHub. " +
                "You have ${BuildConfig.VERSION_NAME}."
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
            setPadding(0, dp(8), 0, 0)
        })
        if (info.notes.isNotEmpty()) {
            content.addView(TextView(this).apply {
                text = info.notes
                textSize = DesignTokens.Type.Detail
                setTextColor(palette.onSurfaceVariant)
                setPadding(0, dp(10), 0, 0)
            })
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        buttons.addView(Button(this).apply {
            text = "Later"
            setOnClickListener {
                UpdatePrefs.setDismissedVersion(this@MainActivity, info.version)
                session.dismiss()
            }
        })
        buttons.addView(Button(this).apply {
            text = if (info.apkUrl.isNotEmpty()) "Download" else "Open release"
            setOnClickListener {
                openExternal(info.apkUrl.ifEmpty { info.releaseUrl })
                session.dismiss()
            }
        })
        content.addView(buttons, topMarginParams())
        finishSheet(session, content)
    }

    // ------------------------------------------------------- settings panel

    /**
     * One icon button for the settings panel's header, in the header
     * gear's sizing language: a 24dp icon with 12dp of padding inside
     * a 48dp touch target, a ripple, and the press scale. The caller
     * gives it the 48dp layout size.
     */
    private fun panelIconButton(iconRes: Int, description: String, onClick: () -> Unit): ImageView {
        val button = ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(palette.onSurface)
            contentDescription = description
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
                null,
                rounded(Color.WHITE, DesignTokens.Radius.Full),
            )
            setOnClickListener { onClick() }
        }
        addPressScale(button)
        return button
    }

    /**
     * PattNG QRCodeDecoder.createQRCode copy: ZXing QRCodeWriter,
     * UTF-8 hint, black on white pixels.
     */
    private fun createQrBitmap(text: String, size: Int = 800): android.graphics.Bitmap? =
        runCatching {
            val hints = mapOf(com.google.zxing.EncodeHintType.CHARACTER_SET to Charsets.UTF_8)
            val bitMatrix = com.google.zxing.qrcode.QRCodeWriter()
                .encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints)
            val pixels = IntArray(size * size) { i ->
                if (bitMatrix.get(i % size, i / size)) 0xff000000.toInt() else 0xffffffff.toInt()
            }
            android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, size, 0, 0, size, size)
            }
        }.getOrNull()

    /** A settings switch in the palette's M3 colors: primary track and onPrimary thumb on, container track and outline thumb off. */
    private fun paletteSwitch(checked: Boolean, onChange: (Boolean) -> Unit): Switch = Switch(this).apply {
        isChecked = checked
        thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(palette.onPrimary, palette.outline),
        )
        trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(palette.primary, palette.surfaceContainerHigh),
        )
        setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
    }

    /** One settings row: a label taking the row's width, a switch at its right. The routing row's shape. */
    private fun switchRow(label: String, switch: Switch): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
        }
        row.addView(
            TextView(this).apply {
                text = label
                textSize = DesignTokens.Type.Body
                setTextColor(palette.onSurface)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(switch)
        // The label is part of the control: tapping anywhere on the
        // row toggles, and a disabled switch dims its whole row so
        // it never looks tappable while it is not.
        row.alpha = if (switch.isEnabled) 1f else 0.45f
        row.setOnClickListener {
            if (switch.isEnabled) switch.isChecked = !switch.isChecked
        }
        return row
    }

    /**
     * The settings panel: routing, then split tunneling. Nothing here
     * saves as it changes: the panel stages the saved values in local
     * state when it opens, every control (the app picker included)
     * mutates only the staged state, and the header's tick writes all
     * of it to the preferences store at once and closes. The header's
     * X, the phone's back button, and a tap on the scrim all close
     * without writing, so the saved settings stand untouched. The one
     * exception is the routing data update button, an immediate action
     * that downloads files rather than a setting value. Once saved,
     * the routing values are read at the next serving config build and
     * the split tunneling values when the VPN Builder is configured,
     * so both land on the next connection.
     *
     * The panel's content swaps between the settings view and the app
     * list view with a short fade, the panel itself staying put. The
     * picker's back row returns to the settings view keeping the
     * staged selection; it does not save it.
     */
    private fun showSettingsPanel() {
        val session = CenterPanelSession()
        val panel = session.panel
        // The swappable content box: the chrome (highlight, top spacer)
        // is the panel's own; everything below it is one of two views.
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Settings scroll inside the panel (user order
        // 2026-12-12): opened sections make the menu longer
        // than the screen, so the content scrolls up and down
        // under a fixed header. The panel itself has no drag
        // or swipe dismissal (CenterPanelSession), scrolling
        // can never sweep it closed; only the tick, the X,
        // the scrim and back leave, staged save unchanged.
        // Height caps at 78 percent of the screen, fraction
        // based like the rest of the layout.
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cap = (resources.displayMetrics.heightPixels * DesignTokens.Component.SheetMaxFraction).toInt()
                val capped = MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
        }
        scroll.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        panel.addView(scroll)
        var currentContent: View = content
        var swapping = false
        fun swapContent(next: View) {
            if (next === currentContent || swapping) return
            val old = currentContent
            currentContent = next
            if (!ValueAnimator.areAnimatorsEnabled()) {
                scroll.removeView(old)
                scroll.addView(next)
                scroll.scrollTo(0, 0)
                return
            }
            swapping = true
            old.animate().alpha(0f)
                .setDuration(DesignTokens.Motion.FadeMs)
                .setInterpolator(DesignTokens.Motion.emphasizedAccelerate())
                .withEndAction {
                    scroll.removeView(old)
                    old.alpha = 1f
                    next.alpha = 0f
                    scroll.addView(next)
                    scroll.scrollTo(0, 0)
                    next.animate().alpha(1f)
                        .setDuration(DesignTokens.Motion.PressReleaseMs)
                        .setInterpolator(DesignTokens.Motion.emphasizedDecelerate())
                        .withEndAction { swapping = false }
                        .start()
                }
                .start()
        }
        // The staged settings: copies of the saved values, taken as
        // the panel opens. Every control below mutates these and only
        // these; the header's tick is the single write back.
        var stagedRoutingEnabled = Engine.routingEnabled(this@MainActivity)
        var stagedBypassLan = Engine.bypassLan(this@MainActivity)
        var stagedVpnMode = Engine.isVpnMode(this@MainActivity)
        var stagedLanSharing = Engine.lanSharing(this@MainActivity)
        var stagedLanAuth = Engine.lanAuthEnabled(this@MainActivity)
        var stagedLanUsername = Engine.lanUsername(this@MainActivity)
        var stagedLanPassword = Engine.lanPassword(this@MainActivity)
        var stagedLanPort = Engine.lanPort(this@MainActivity).toString()
        var stagedTheme = DesignTokens.themeModeById(Engine.appThemeId(this@MainActivity))
        var stagedPureBlack = Engine.pureBlack(this@MainActivity)
        var stagedGeoSource = Engine.geoSource(this@MainActivity)
        var stagedPerAppEnabled = Engine.perAppEnabled(this@MainActivity)
        var stagedPerAppBypass = Engine.perAppBypass(this@MainActivity)
        val stagedPerAppSet = Engine.perAppSet(this@MainActivity).toMutableSet()
        // The installed app list, loaded once per panel on a background
        // thread and cached here for the panel's lifetime.
        var cachedApps: List<AppEntry>? = null
        // The Apps row's state line, created now and placed by the
        // split tunneling section below; the app list keeps it current.
        val appsStateView = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
        }
        fun updateAppsState() {
            val count = stagedPerAppSet.size
            appsStateView.text = if (count == 0) "No apps selected" else "$count selected"
        }
        updateAppsState()

        /**
         * The app list view: a back row to the settings view, a search
         * field, and the installed apps in PattNG's order (selected
         * first, then non-system before system, then the collator on
         * the app name). WayOut's own package is never listed: its
         * traffic must never enter its own VPN. Tapping a row toggles
         * the app in the staged set only; the tick in the settings
         * header is what saves it.
         */
        fun buildAppListView(): LinearLayout {
            val root = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            val backRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
                val states = StateListDrawable()
                states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                background = states
                setOnClickListener {
                    updateAppsState()
                    swapContent(content)
                }
            }
            addPressScale(backRow)
            val backIcon = ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_back)
                setColorFilter(palette.onSurface)
            }
            backRow.addView(backIcon, LinearLayout.LayoutParams(dp(24), dp(24)))
            backRow.addView(TextView(this@MainActivity).apply {
                text = "Settings"
                textSize = DesignTokens.Type.Body
                setTextColor(palette.onSurface)
                setPadding(dp(DesignTokens.Space.S1), 0, 0, 0)
            })
            root.addView(backRow)
            val rowsBox = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            val rowEntries = ArrayList<Pair<LinearLayout, AppEntry>>()
            val search = EditText(this@MainActivity).apply {
                hint = "Search apps"
                textSize = DesignTokens.Type.Detail
                setSingleLine(true)
                setTextColor(palette.onSurface)
                setHintTextColor(palette.onSurfaceVariant)
                background = rounded(palette.surfaceContainer, DesignTokens.Radius.Chip, palette.outlineVariant)
                setPadding(dp(DesignTokens.Space.S2), dp(10), dp(DesignTokens.Space.S2), dp(10))
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        val query = s?.toString().orEmpty()
                        for ((row, entry) in rowEntries) {
                            row.visibility = if (
                                query.isEmpty() ||
                                entry.label.contains(query, ignoreCase = true) ||
                                entry.packageName.contains(query, ignoreCase = true)
                            ) View.VISIBLE else View.GONE
                        }
                    }
                })
            }
            root.addView(
                search,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(0, dp(DesignTokens.Space.S1), 0, dp(DesignTokens.Space.S1))
                },
            )
            val scroll = ScrollView(this@MainActivity).apply { addView(rowsBox) }
            root.addView(
                scroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (resources.displayMetrics.heightPixels * 0.45f).toInt(),
                ),
            )
            fun populate(entries: List<AppEntry>) {
                rowsBox.removeAllViews()
                rowEntries.clear()
                // The panel's staged set itself, shared with the
                // settings view: toggles here are the same staged
                // selection the Apps row counts and the tick saves.
                val selected = stagedPerAppSet
                val collator = java.text.Collator.getInstance()
                val sorted = entries.sortedWith { a, b ->
                    val selA = if (a.packageName in selected) 0 else 1
                    val selB = if (b.packageName in selected) 0 else 1
                    if (selA != selB) {
                        selA - selB
                    } else {
                        val sysA = if (a.system) 1 else 0
                        val sysB = if (b.system) 1 else 0
                        if (sysA != sysB) sysA - sysB else collator.compare(a.label, b.label)
                    }
                }
                for (entry in sorted) {
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                        setPadding(dp(DesignTokens.Space.S1), dp(10), dp(DesignTokens.Space.S1), dp(10))
                        val states = StateListDrawable()
                        states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                        states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                        background = states
                    }
                    addPressScale(row)
                    val iconView = ImageView(this@MainActivity).apply {
                        setImageDrawable(entry.icon)
                        outlineProvider = object : android.view.ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: android.graphics.Outline) {
                                outline.setRoundRect(
                                    0, 0, view.width, view.height,
                                    dp(DesignTokens.Radius.Chip).toFloat(),
                                )
                            }
                        }
                        clipToOutline = true
                    }
                    row.addView(iconView, LinearLayout.LayoutParams(dp(40), dp(40)))
                    val texts = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(DesignTokens.Space.S2), 0, 0, 0)
                    }
                    texts.addView(TextView(this@MainActivity).apply {
                        text = entry.label
                        textSize = DesignTokens.Type.Body
                        setTextColor(palette.onSurface)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    texts.addView(TextView(this@MainActivity).apply {
                        text = entry.packageName
                        textSize = DesignTokens.Type.Small
                        setTextColor(palette.onSurfaceVariant)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    val check = TextView(this@MainActivity).apply {
                        textSize = 17f
                        typeface = rajdhaniBold
                        setTextColor(palette.primary)
                    }
                    fun markCheck() {
                        check.text = if (entry.packageName in selected) "✓" else ""
                    }
                    markCheck()
                    row.addView(check)
                    row.setOnClickListener {
                        if (entry.packageName in selected) selected.remove(entry.packageName) else selected.add(entry.packageName)
                        markCheck()
                        updateAppsState()
                    }
                    rowsBox.addView(row)
                    rowEntries.add(row to entry)
                }
            }
            val cached = cachedApps
            if (cached != null) {
                populate(cached)
            } else {
                rowsBox.addView(TextView(this@MainActivity).apply {
                    text = "Loading apps"
                    textSize = DesignTokens.Type.Detail
                    setTextColor(palette.onSurfaceVariant)
                    setPadding(0, dp(DesignTokens.Space.S2), 0, 0)
                })
                Thread({
                    val pm = packageManager
                    val own = packageName
                    val loaded = ArrayList<AppEntry>()
                    for (info in pm.getInstalledApplications(0)) {
                        if (info.packageName == own) continue
                        loaded.add(
                            AppEntry(
                                packageName = info.packageName,
                                label = pm.getApplicationLabel(info).toString(),
                                icon = runCatching { pm.getApplicationIcon(info) }.getOrNull(),
                                system = info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                            ),
                        )
                    }
                    cachedApps = loaded
                    runOnUiThread {
                        if (!session.isDismissed && currentContent === root) populate(loaded)
                    }
                }, "wayout-app-list").start()
            }
            return root
        }

        // The header row: the title, then the only two ways out that
        // the panel's own chrome offers. X discards the staged values
        // (it takes the plain dismissal path, like back and the
        // scrim); the tick writes every staged value to the store at
        // once, then closes the same way.
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            sheetTitle("Settings"),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val discardButton = panelIconButton(R.drawable.ic_close, "Discard changes and close") {
            session.dismiss()
        }
        headerRow.addView(
            discardButton,
            LinearLayout.LayoutParams(
                dp(DesignTokens.Component.MinTouchDp),
                dp(DesignTokens.Component.MinTouchDp),
            ),
        )
        val saveButton = panelIconButton(R.drawable.ic_check, "Save settings") {
            val lanPortValue = stagedLanPort.trim().toIntOrNull()
            if (lanPortValue == null || lanPortValue !in 1..65535 ||
                lanPortValue == CoreManager.SOCKS_PORT || lanPortValue == AetherSupervisor.PORT
            ) {
                Toast.makeText(
                    this@MainActivity,
                    "Port must be 1 to 65535, not ${CoreManager.SOCKS_PORT} or ${AetherSupervisor.PORT}",
                    Toast.LENGTH_LONG,
                ).show()
                return@panelIconButton
            }
            val networkSettingsChanged =
                stagedRoutingEnabled != Engine.routingEnabled(this@MainActivity) ||
                    stagedBypassLan != Engine.bypassLan(this@MainActivity) ||
                    stagedGeoSource != Engine.geoSource(this@MainActivity) ||
                    stagedPerAppEnabled != Engine.perAppEnabled(this@MainActivity) ||
                    stagedPerAppBypass != Engine.perAppBypass(this@MainActivity) ||
                    stagedPerAppSet.toSet() != Engine.perAppSet(this@MainActivity) ||
                    stagedVpnMode != Engine.isVpnMode(this@MainActivity) ||
                    stagedLanSharing != Engine.lanSharing(this@MainActivity) ||
                    stagedLanAuth != Engine.lanAuthEnabled(this@MainActivity) ||
                    stagedLanUsername != Engine.lanUsername(this@MainActivity) ||
                    stagedLanPassword != Engine.lanPassword(this@MainActivity) ||
                    lanPortValue != Engine.lanPort(this@MainActivity)
            Engine.setRoutingEnabled(this@MainActivity, stagedRoutingEnabled)
            Engine.setBypassLan(this@MainActivity, stagedBypassLan)
            Engine.setVpnMode(this@MainActivity, stagedVpnMode)
            Engine.setLanProxy(
                this@MainActivity, stagedLanSharing, stagedLanAuth,
                stagedLanUsername, stagedLanPassword, lanPortValue,
            )
            Engine.setGeoSource(this@MainActivity, stagedGeoSource)
            Engine.setPerAppEnabled(this@MainActivity, stagedPerAppEnabled)
            Engine.setPerAppBypass(this@MainActivity, stagedPerAppBypass)
            Engine.setPerAppSet(this@MainActivity, stagedPerAppSet.toSet())
            val themeChanged = stagedTheme.id != Engine.appThemeId(this@MainActivity) ||
                stagedPureBlack != Engine.pureBlack(this@MainActivity)
            Engine.setAppThemeId(this@MainActivity, stagedTheme.id)
            Engine.setPureBlack(this@MainActivity, stagedPureBlack)
            // Honest apply narration (slice 3): routing, bypass
            // LAN, per-app and geo source land on the next
            // connection, and the status line says so while a
            // session is running instead of implying live apply.
            if (networkSettingsChanged) Engine.narrateSettingsSaved()
            if (themeChanged) {
                // Recreate only after the panel window is gone:
                // recreating under the exit animation orphaned the
                // dialog and crashed on its dismiss.
                session.dismissNow()
                recreate()
            } else {
                session.dismiss()
            }
        }
        headerRow.addView(
            saveButton,
            LinearLayout.LayoutParams(
                dp(DesignTokens.Component.MinTouchDp),
                dp(DesignTokens.Component.MinTouchDp),
            ).apply { marginStart = dp(DesignTokens.Space.S1) },
        )
        // Fixed header above the scroll: title, X and tick
        // never scroll away.
        panel.addView(headerRow, panel.indexOfChild(scroll))

        // Openable sections, the HWA settings shape: a tappable
        // header with a chevron, a short explanation first inside,
        // then the section's controls. One section open at a time
        // keeps the panel short; tapping the open one closes it.
        val sectionBodies = ArrayList<LinearLayout>()
        val sectionChevrons = ArrayList<ImageView>()
        // Expand and collapse animate the body's real height on the
        // M3 emphasized curve, content fading with it. A fade pop
        // with a layout jump is what made sections feel raw.
        fun animateSectionHeight(body: LinearLayout, open: Boolean) {
            body.animate().cancel()
            if (!ValueAnimator.areAnimatorsEnabled()) {
                body.visibility = if (open) View.VISIBLE else View.GONE
                body.layoutParams.height = LinearLayout.LayoutParams.WRAP_CONTENT
                body.alpha = 1f
                return
            }
            if (open) {
                body.visibility = View.VISIBLE
                body.measure(
                    View.MeasureSpec.makeMeasureSpec(content.width, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                )
                val target = body.measuredHeight
                body.layoutParams.height = 0
                body.alpha = 0f
                ValueAnimator.ofInt(0, target).apply {
                    duration = DesignTokens.Motion.ExpandMs
                    interpolator = DesignTokens.Motion.emphasized()
                    addUpdateListener { animator ->
                        body.layoutParams.height = animator.animatedValue as Int
                        body.alpha = animator.animatedFraction
                        body.requestLayout()
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            body.layoutParams.height =
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            body.alpha = 1f
                            body.requestLayout()
                        }
                    })
                    start()
                }
            } else {
                val from = body.height
                ValueAnimator.ofInt(from, 0).apply {
                    duration = DesignTokens.Motion.CollapseMs
                    interpolator = DesignTokens.Motion.emphasized()
                    addUpdateListener { animator ->
                        body.layoutParams.height = animator.animatedValue as Int
                        body.alpha = 1f - animator.animatedFraction
                        body.requestLayout()
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            body.visibility = View.GONE
                            body.layoutParams.height =
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            body.alpha = 1f
                            body.requestLayout()
                        }
                    })
                    start()
                }
            }
        }
        fun section(title: String, explanation: String): LinearLayout {
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding(dp(DesignTokens.Space.S2), 0, dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S2))
            }
            // A real vector chevron, centered by construction. The
            // text glyph sat low in its circle on the font baseline.
            val chevron = ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron)
                setColorFilter(palette.onSurfaceVariant)
                setPadding(dp(6), dp(6), dp(6), dp(6))
                background = rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Full)
            }
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPadding(dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1), dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1))
                val states = StateListDrawable()
                states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                background = states
                setOnClickListener {
                    val opening = body.visibility != View.VISIBLE
                    for ((index, other) in sectionBodies.withIndex()) {
                        if (other !== body && other.visibility == View.VISIBLE) {
                            animateSectionHeight(other, open = false)
                            sectionChevrons[index].animate().rotation(0f)
                                .setDuration(DesignTokens.Motion.CollapseMs)
                                .setInterpolator(DesignTokens.Motion.emphasized()).start()
                        }
                    }
                    animateSectionHeight(body, open = opening)
                    chevron.animate().rotation(if (opening) 180f else 0f)
                        .setDuration(
                            if (opening) DesignTokens.Motion.ExpandMs
                            else DesignTokens.Motion.CollapseMs,
                        )
                        .setInterpolator(DesignTokens.Motion.emphasized()).start()
                }
            }
            addPressScale(header)
            header.addView(
                TextView(this).apply {
                    text = title
                    textSize = DesignTokens.Type.Body
                    typeface = rajdhaniBold
                    setTextColor(palette.onSurface)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            header.addView(chevron, LinearLayout.LayoutParams(dp(32), dp(32)))
            body.addView(TextView(this).apply {
                text = explanation
                textSize = DesignTokens.Type.Detail
                setTextColor(palette.onSurfaceVariant)
                setLineSpacing(0f, 1.25f)
                setPadding(0, 0, 0, dp(DesignTokens.Space.S1))
            })
            // Each section is its own card: filled surface, hairline
            // border, large radius. Asha's card shape.
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(
                    palette.surfaceContainer, DesignTokens.Radius.Card, palette.outlineVariant,
                )
            }
            card.addView(header)
            card.addView(body)
            content.addView(card, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(DesignTokens.Space.S1) })
            sectionBodies.add(body)
            sectionChevrons.add(chevron)
            return body
        }
        val modeBody = section(
            "Connection mode",
            "VPN covers the whole phone. Proxy only serves the SOCKS proxy, no VPN. " +
                "Both can share the SOCKS proxy on your local network while " +
                "connected, set below. Applies on the next connection.",
        )
        val modeMarks = ArrayList<TextView>()
        fun markModes() {
            modeMarks[0].text = if (stagedVpnMode) "\u25cf" else "\u25cb"
            modeMarks[1].text = if (stagedVpnMode) "\u25cb" else "\u25cf"
        }
        for ((label, vpn) in listOf("VPN" to true, "Proxy only" to false)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
                setOnClickListener { stagedVpnMode = vpn; markModes() }
            }
            addPressScale(row)
            row.addView(TextView(this).apply {
                text = label
                textSize = DesignTokens.Type.Body
                setTextColor(palette.onSurface)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val mark = TextView(this).apply { textSize = 15f; setTextColor(palette.primary) }
            modeMarks.add(mark)
            row.addView(mark)
            modeBody.addView(row)
        }
        markModes()
        // Local network proxy: PattNG proxy sharing settings.
        // Settings keeps the switch, credentials and port. The
        // QR lives behind the top Share proxy button.
        val lanBody = section(
            "Local network proxy",
            "Other devices on this network, or on your hotspot, can use " +
                "WayOut as their SOCKS proxy while connected. Tap the share " +
                "button at the top for the QR. Applies on the next connection.",
        )
        fun lanField(hint: String, initial: String, password: Boolean, numeric: Boolean, onChange: (String) -> Unit): EditText =
            EditText(this).apply {
                this.hint = hint
                setText(initial)
                textSize = DesignTokens.Type.Body
                setSingleLine(true)
                setTextColor(palette.onSurface)
                setHintTextColor(palette.onSurfaceVariant)
                background = rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip, palette.outlineVariant)
                setPadding(dp(DesignTokens.Space.S2), dp(10), dp(DesignTokens.Space.S2), dp(10))
                inputType = when {
                    password -> android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                    numeric -> android.text.InputType.TYPE_CLASS_NUMBER
                    else -> android.text.InputType.TYPE_CLASS_TEXT
                }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        onChange(s?.toString().orEmpty())
                    }
                })
            }
        val lanSharingSwitch = paletteSwitch(stagedLanSharing) { isChecked ->
            stagedLanSharing = isChecked
        }
        lanBody.addView(switchRow("Share on local network", lanSharingSwitch))
        val lanUsernameField = lanField("Username", stagedLanUsername, password = false, numeric = false) {
            stagedLanUsername = it
        }
        val lanPasswordField = lanField("Password", stagedLanPassword, password = true, numeric = false) {
            stagedLanPassword = it
        }
        fun markLanAuthFields() {
            for (field in listOf(lanUsernameField, lanPasswordField)) {
                field.isEnabled = stagedLanAuth
                field.alpha = if (stagedLanAuth) 1f else 0.45f
            }
        }
        val lanAuthSwitch = paletteSwitch(stagedLanAuth) { isChecked ->
            stagedLanAuth = isChecked
            markLanAuthFields()
        }
        lanBody.addView(switchRow("Require username and password", lanAuthSwitch))
        lanBody.addView(lanUsernameField, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(DesignTokens.Space.S1) })
        lanBody.addView(lanPasswordField, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(DesignTokens.Space.S1) })
        markLanAuthFields()
        val lanPortField = lanField("Port", stagedLanPort, password = false, numeric = true) {
            stagedLanPort = it
        }
        lanBody.addView(TextView(this).apply {
            text = "Port"
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
            setPadding(0, dp(DesignTokens.Space.S1), 0, dp(4))
        })
        lanBody.addView(lanPortField, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        val appearanceBody = section(
            "Appearance",
            "Dark is the deep navy Obsidian. Light is the pearl Daylight. Pure black turns dark into true black, cards outlined in hairline.",
        )
        val themeMarks = ArrayList<TextView>()
        fun markThemes() {
            for ((index, mode) in DesignTokens.ThemeMode.entries.withIndex()) {
                val mark = themeMarks[index]
                if (mode == stagedTheme) {
                    mark.text = "\u25cf"
                    mark.setTextColor(palette.primary)
                } else {
                    mark.text = "\u25cb"
                    mark.setTextColor(palette.onSurfaceVariant)
                }
            }
        }
        val systemDarkNow = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        for (mode in DesignTokens.ThemeMode.entries) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
                val states = StateListDrawable()
                states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                background = states
                setOnClickListener {
                    stagedTheme = mode
                    markThemes()
                }
            }
            addPressScale(row)
            val swatch = DesignTokens.themeSwatch(mode, stagedPureBlack, systemDarkNow)
            for (dotColor in listOf(swatch.first, swatch.second, swatch.third)) {
                row.addView(View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(dotColor)
                        setStroke(dp(1), palette.outlineVariant)
                    }
                }, LinearLayout.LayoutParams(dp(14), dp(14)).apply {
                    marginEnd = dp(DesignTokens.Space.S1 / 2)
                })
            }
            row.addView(
                TextView(this).apply {
                    text = mode.displayName
                    textSize = DesignTokens.Type.Body
                    setTextColor(palette.onSurface)
                    setPadding(dp(DesignTokens.Space.S1), 0, 0, 0)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            val mark = TextView(this).apply { textSize = 15f }
            themeMarks.add(mark)
            row.addView(mark)
            appearanceBody.addView(row)
        }
        markThemes()
        val pureBlackSwitch = paletteSwitch(stagedPureBlack) { isChecked ->
            stagedPureBlack = isChecked
        }
        appearanceBody.addView(switchRow("Pure black", pureBlackSwitch))
        val routingBody = section(
            "Routing",
            "Iranian and local sites and addresses open directly, and so does " +
                "BitTorrent traffic. Ads are blocked, and UDP to port 443 is blocked. " +
                "Names for the direct sites are resolved by this phone's own DNS, " +
                "directly; other names are resolved through your connection. The " +
                "rest goes through your connection. Changes apply on the next " +
                "connection or exit switch. Limit: WayOut listens on two local " +
                "SOCKS ports on this phone, ${CoreManager.SOCKS_PORT} for the full " +
                "connection and ${AetherSupervisor.PORT} for the entry alone, both " +
                "with no password. Another app that knows a port can dial it " +
                "directly and skip routing, and the entry port also skips your " +
                "exit config.",
        )
        // Bypass LAN is a single-line option, not a section, but it
        // wears the same card and the same font as the sections:
        // every option in this menu is one rounded rectangle.
        val bypassLanSwitch = paletteSwitch(stagedBypassLan) { isChecked ->
            stagedBypassLan = isChecked
        }
        val bypassCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1), dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1))
            background = rounded(
                palette.surfaceContainer, DesignTokens.Radius.Card, palette.outlineVariant,
            )
            setOnClickListener { bypassLanSwitch.isChecked = !bypassLanSwitch.isChecked }
        }
        val bypassTexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bypassTexts.addView(TextView(this).apply {
            text = "Bypass LAN"
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        bypassTexts.addView(TextView(this).apply {
            text = "Local network goes direct. Applies on the next connection."
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        })
        bypassCard.addView(
            bypassTexts,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        bypassCard.addView(bypassLanSwitch)
        content.addView(bypassCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(DesignTokens.Space.S1) })
        val splitBody = section(
            "Split tunneling",
            "Choose which apps use WayOut. Changes apply on the next connection. " +
                "Limit: WayOut listens on two local SOCKS ports on this phone, " +
                "${CoreManager.SOCKS_PORT} for the full connection and " +
                "${AetherSupervisor.PORT} for the entry alone, both with no " +
                "password. Another app that knows a port can use it directly " +
                "and skip these choices, and the entry port also skips your " +
                "exit config.",
        )
        // Share log lives here now, not on the main page: a card
        // exactly like Bypass LAN, Rajdhani label, but an action,
        // not a staged option. Tapping dismisses the panel and
        // shares at once.
        val shareCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1), dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1))
            background = rounded(
                palette.surfaceContainer, DesignTokens.Radius.Card, palette.outlineVariant,
            )
            contentDescription = "Share log. Addresses and destinations redacted."
            setOnClickListener {
                session.dismiss()
                shareLog()
            }
        }
        val shareTexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        shareTexts.addView(TextView(this).apply {
            text = "Share log"
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        shareTexts.addView(TextView(this).apply {
            // The export redacts IP addresses, destinations,
            // candidate endpoints, the Wi-Fi or carrier name and
            // the device model. The warning names what still
            // rides along before the chooser opens.
            text = "IPs, destinations and network name are redacted. " +
                "It still holds config names, countries, timing and error text."
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        })
        shareCard.addView(
            shareTexts,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val shareIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_share)
            setColorFilter(palette.onSurfaceVariant)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        shareCard.addView(shareIcon, LinearLayout.LayoutParams(dp(32), dp(32)))
        addPressScale(shareCard)
        content.addView(shareCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(DesignTokens.Space.S1) })

        // The routing row: label and switch on one line.
        val routingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
        }
        routingRow.addView(
            TextView(this).apply {
                text = "Routing"
                textSize = DesignTokens.Type.Body
                setTextColor(palette.onSurface)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val routingSwitch = Switch(this).apply {
            isChecked = stagedRoutingEnabled
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(palette.onPrimary, palette.outline),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(palette.primary, palette.surfaceContainerHigh),
            )
            setOnCheckedChangeListener { _, isChecked ->
                stagedRoutingEnabled = isChecked
            }
        }
        routingRow.addView(routingSwitch)
        routingRow.setOnClickListener { routingSwitch.isChecked = !routingSwitch.isChecked }
        routingBody.addView(routingRow)

        // The routing data source rows, the country rows' shape with a
        // radio mark for the staged source.
        routingBody.addView(TextView(this).apply {
            text = "ROUTING DATA"
            textSize = DesignTokens.Type.Label
            typeface = rajdhaniBold
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(DesignTokens.Space.S3), 0, dp(DesignTokens.Space.S1))
        })
        val indicators = ArrayList<TextView>()
        fun markSources() {
            for ((index, source) in GeoAssets.SOURCES.withIndex()) {
                val mark = indicators[index]
                if (source.id == stagedGeoSource) {
                    mark.text = "●"
                    mark.setTextColor(palette.primary)
                } else {
                    mark.text = "○"
                    mark.setTextColor(palette.onSurfaceVariant)
                }
            }
        }
        for (source in GeoAssets.SOURCES) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
                val states = StateListDrawable()
                states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                background = states
                setOnClickListener {
                    stagedGeoSource = source.id
                    markSources()
                }
            }
            addPressScale(row)
            row.addView(
                TextView(this).apply {
                    text = source.displayName
                    textSize = DesignTokens.Type.Body
                    setTextColor(palette.onSurface)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            val mark = TextView(this).apply { textSize = 15f }
            indicators.add(mark)
            row.addView(mark)
            routingBody.addView(row)
        }
        markSources()

        // The update button and its status line.
        val status = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
        }
        status.text = geoStatusLine(failed = false)
        var updating = false
        val updateButton = Button(this).apply {
            text = "Update routing data"
            textSize = DesignTokens.Type.Body
            isAllCaps = false
            setTextColor(palette.onPrimary)
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
            states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
            background = RippleDrawable(ColorStateList.valueOf(Color.argb(64, 255, 255, 255)), states, rounded(Color.WHITE, DesignTokens.Radius.Full))
            setOnClickListener {
                if (updating) return@setOnClickListener
                if (stagedGeoSource != Engine.geoSource(this@MainActivity)) {
                    status.text = "Save settings first, then update routing data."
                    return@setOnClickListener
                }
                updating = true
                isEnabled = false
                status.text = "Updating..."
                GeoAssets.update(this@MainActivity) { ok ->
                    runOnUiThread {
                        if (session.isDismissed) return@runOnUiThread
                        updating = false
                        isEnabled = true
                        status.text = geoStatusLine(failed = !ok)
                    }
                }
            }
        }
        routingBody.addView(
            updateButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(DesignTokens.Component.MinTouchDp + 4)).apply {
                setMargins(0, dp(DesignTokens.Space.S2), 0, 0)
            },
        )
        routingBody.addView(status)

        // The split tunneling section: PattNG's per-app system. Its
        // preferences are read when the VPN Builder is configured, so
        // changes land on the next connection, as the note says.
        val bypassNote = TextView(this).apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, 0)
        }
        fun markBypassNote() {
            bypassNote.text = if (stagedPerAppBypass) {
                "Selected apps skip WayOut and use your network directly."
            } else {
                "Only selected apps use WayOut. Others use your network directly."
            }
        }
        markBypassNote()
        // The bypass switch's change also refreshes the explanation
        // under it, which follows the mode.
        val bypassSwitch = paletteSwitch(stagedPerAppBypass) { isChecked ->
            stagedPerAppBypass = isChecked
            markBypassNote()
        }
        bypassSwitch.isEnabled = stagedPerAppEnabled
        val bypassRow = switchRow("Bypass mode", bypassSwitch)
        // The Apps row is declared below; the split switch keeps it
        // and the bypass row honest about being off.
        var appsRowRef: LinearLayout? = null
        val splitSwitch = paletteSwitch(stagedPerAppEnabled) { isChecked ->
            stagedPerAppEnabled = isChecked
            bypassSwitch.isEnabled = isChecked
            bypassRow.alpha = if (isChecked) 1f else 0.45f
            appsRowRef?.let {
                it.isEnabled = isChecked
                it.alpha = if (isChecked) 1f else 0.45f
            }
        }
        splitBody.addView(switchRow("Split tunneling", splitSwitch))
        splitBody.addView(bypassRow)
        splitBody.addView(bypassNote)
        val appsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
            setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
            states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
            background = states
            setOnClickListener { if (stagedPerAppEnabled) swapContent(buildAppListView()) }
        }
        appsRowRef = appsRow
        appsRow.isEnabled = stagedPerAppEnabled
        appsRow.alpha = if (stagedPerAppEnabled) 1f else 0.45f
        addPressScale(appsRow)
        appsRow.addView(
            TextView(this).apply {
                text = "Apps"
                textSize = DesignTokens.Type.Body
                setTextColor(palette.onSurface)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        appsRow.addView(appsStateView)
        splitBody.addView(appsRow, withTopMargin(appsRow, DesignTokens.Space.S1))
        session.show()
    }

    /**
     * The routing data status line, honest about source and
     * age (slice 3): there is no built-in geo data, files are
     * downloaded through the tunnel at connect or by this
     * update, and a source change alone replaces nothing.
     */
    private fun geoStatusLine(failed: Boolean): String {
        val updatedAt = Engine.geoUpdatedAt(this)
        val date = SimpleDateFormat("d MMM yyyy", Locale.US).format(Date(updatedAt))
        val source = GeoAssets.SOURCES.firstOrNull { it.id == Engine.geoSource(this) }?.displayName
            ?: Engine.geoSource(this)
        return when {
            failed && updatedAt == 0L -> "Update failed. Data downloads at connect. Saved source: $source, latest release."
            failed -> "Update failed. Last update $date. Saved source: $source, latest release."
            updatedAt == 0L -> "Downloads at connect. Saved source: $source, latest release."
            // The saved source and the files on disk can differ
            // after a source change until an update or a connect
            // replaces them; the line does not claim otherwise.
            else -> "Updated $date. Saved source: $source, latest release. Files change on update or at connect."
        }
    }

    private fun showCountryDialog() {
        // The country sheet opens at the shared default height; the
        // list scrolls inside. Dragging the handle up grows it to
        // the shared sheet maximum, dragging down shrinks and
        // then closes.
        val session = SheetSession(DesignTokens.Component.SheetDefaultFraction, DesignTokens.Component.SheetMaxFraction)
        val sheet = session.sheet
        sheet.addView(TextView(this).apply {
            text = "Exit country"
            textSize = DesignTokens.Type.SheetTitle
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        sheet.addView(TextView(this).apply {
            text = "Exits are tried in random order. The first that answers serves."
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, dp(DesignTokens.Space.S1))
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(savedExitsEntry(session))
        list.addView(subscriptionsEntry(session))
        list.addView(countryRow(session, null, "\uD83C\uDF10  Automatic", "Any country. Random order, first that answers serves."))
        for ((country, count) in Countries.selectable(this)) {
            list.addView(
                countryRow(
                    session, country.code, "${country.flag}  ${country.name}",
                    if (count > 0) "$count configs in cached list" else null,
                ),
            )
        }
        val scroll = SheetScrollView(session).apply { addView(list) }
        // Windscribe copy: HandleScrollHaptic ticks TextHandleMove
        // only after the first visible item moves by a threshold of
        // 3 items, then re-arms from the new index. Named adaptation:
        // this sheet is a ScrollView of rows, not a LazyColumn, so
        // the first visible item index is counted from row tops
        // against scrollY, and TEXT_HANDLE_MOVE is the View constant
        // for Compose HapticFeedbackType.TextHandleMove.
        var lastItemIndex = 0
        scroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            var firstVisibleItemIndex = 0
            for (i in 0 until list.childCount) {
                if (list.getChildAt(i).top <= scrollY) firstVisibleItemIndex = i else break
            }
            if (kotlin.math.abs(firstVisibleItemIndex - lastItemIndex) >= 3) {
                // Named adaptation, user order 2026-12-12: one platform
                // step stronger than Windscribe TextHandleMove.
                scroll.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                lastItemIndex = firstVisibleItemIndex
            }
        }
        sheet.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        session.show()
    }

    /**
     * Saved exits, above Automatic: an openable entry listing every
     * starred exit with an X to remove it. Tapping the header's
     * select area chooses Saved exits, so the pool becomes exactly
     * the starred configs; the chevron opens and closes the list.
     */
    private fun savedExitsEntry(session: SheetSession): View {
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(DesignTokens.Space.S2), 0, 0, dp(DesignTokens.Space.S1))
        }
        fun renderBody() {
            body.removeAllViews()
            val saved = SavedExits.all(this)
            if (saved.isEmpty()) {
                body.addView(TextView(this).apply {
                    text = "No saved exits yet. Tap the star on a connected exit to save it."
                    textSize = DesignTokens.Type.Detail
                    setTextColor(palette.onSurfaceVariant)
                    setPadding(dp(DesignTokens.Space.S1), dp(8), dp(DesignTokens.Space.S1), dp(8))
                })
                return
            }
            for (entry in saved) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                    setPadding(dp(DesignTokens.Space.S1), dp(8), dp(DesignTokens.Space.S1), dp(8))
                    val states = StateListDrawable()
                    states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                    states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                    background = states
                    contentDescription = "Use this saved exit"
                    // Exact pick: this starred config, checked
                    // and proven live, or remembered for next
                    // connect when off. Header still selects
                    // the whole saved pool. X keeps removal.
                    setOnClickListener {
                        Engine.pickSavedExact(this@MainActivity, entry.raw)
                        session.dismiss()
                        refresh()
                    }
                }
                addPressScale(row)
                val flag = Countries.flagOf(entry.country)
                val countryName = if (entry.country.isNotEmpty()) Countries.nameOf(entry.country) else ""
                row.addView(
                    TextView(this).apply {
                        text = listOf(flag, countryName, entry.exitIp)
                            .filter { it.isNotEmpty() }.joinToString("  ")
                        textSize = DesignTokens.Type.Body
                        setTextColor(palette.onSurface)
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                if (SavedExits.exactPick(this) == entry.raw) {
                    row.addView(TextView(this).apply {
                        text = "\u2713"
                        textSize = 17f
                        typeface = rajdhaniBold
                        setTextColor(palette.primary)
                        setPadding(0, 0, dp(DesignTokens.Space.S1), 0)
                    })
                }
                row.addView(TextView(this).apply {
                    text = "\u2715"
                    textSize = 16f
                    gravity = Gravity.CENTER
                    minWidth = dp(DesignTokens.Component.MinTouchDp)
                    minHeight = dp(DesignTokens.Component.MinTouchDp)
                    setTextColor(palette.onSurfaceVariant)
                    contentDescription = "Remove from saved exits"
                    setOnClickListener {
                        SavedExits.remove(this@MainActivity, entry.raw)
                        Engine.onFavoritesChanged()
                        renderBody()
                    }
                })
                body.addView(row)
            }
        }
        val chevron = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron)
            setColorFilter(palette.onSurfaceVariant)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Full)
            contentDescription = "Show saved exits"
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
            setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
            states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
            background = states
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = "\u2B50  Saved exits"
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        texts.addView(TextView(this).apply {
            text = "Starred exits only, checked first"
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        })
        texts.setOnClickListener {
            Engine.setCountry(this@MainActivity, Engine.SAVED_CODE)
            session.dismiss()
            refresh()
        }
        header.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (Engine.selectedCountryCode == Engine.SAVED_CODE) {
            header.addView(TextView(this).apply {
                text = "\u2713"
                textSize = 17f
                typeface = rajdhaniBold
                setTextColor(palette.primary)
                setPadding(0, 0, dp(DesignTokens.Space.S1), 0)
            })
        }
        chevron.setOnClickListener {
            val opening = body.visibility != View.VISIBLE
            if (opening) renderBody()
            body.visibility = if (opening) View.VISIBLE else View.GONE
            chevron.animate().rotation(if (opening) 180f else 0f)
                .setDuration(
                    if (opening) DesignTokens.Motion.ExpandMs
                    else DesignTokens.Motion.CollapseMs,
                )
                .setInterpolator(DesignTokens.Motion.emphasized()).start()
        }
        header.addView(chevron, LinearLayout.LayoutParams(dp(32), dp(32)))
        container.addView(header)
        container.addView(body)
        return container
    }

    // ------------------------------------------------------- subscriptions

    // The add dialog's blank, waiting on the scanner's result
    // (PattNG's SCAN_RESULT contract). Cleared when filled.
    private var pendingScanTarget: EditText? = null
    private val reqQrScan = 43

    // Display name of the selected SUB:/ONE: pool, cached by code:
    // refresh() runs on a cadence and must not re-read the store.
    private var subLabelCode: String? = null
    private var subLabelName: String? = null

    /**
     * The selected subscription or single config's name, when the
     * pool code is SUB:<id> or ONE:<id>; null for every other pool.
     * A code whose entry is gone reads as Subscriptions, never as
     * the raw code and never dressed up as Automatic.
     */
    private fun subscriptionLabel(): String? {
        val code = Engine.selectedCountryCode ?: return null
        if (!code.startsWith("SUB:") && !code.startsWith("ONE:")) return null
        if (code == subLabelCode) return subLabelName
        val id = code.substringAfter(':')
        val name = Subscriptions.all(this).firstOrNull { it.id == id }?.name
            ?: "Subscriptions"
        subLabelCode = code
        subLabelName = name
        return name
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    /**
     * Subscriptions, between Saved exits and Automatic: an openable
     * entry in the Saved exits shape (header, chevron, indented
     * rows with X removal and a check on the selected one), holding
     * the user's own subscription links and single configs. The
     * plus before the chevron opens the add dialog; the header text
     * and the chevron both open and close the list, since there is
     * no one Subscriptions pool for a header tap to select. A
     * subscription row selects that subscription as the pool, a
     * single config row picks exactly that config (PattNG's
     * SubSetting list rows, adapted: name over detail, remove at
     * the end).
     */
    private fun subscriptionsEntry(session: SheetSession): View {
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(DesignTokens.Space.S2), 0, 0, dp(DesignTokens.Space.S1))
        }
        val headerCheck = TextView(this).apply {
            text = "\u2713"
            textSize = 17f
            typeface = rajdhaniBold
            setTextColor(palette.primary)
            setPadding(0, 0, dp(DesignTokens.Space.S1), 0)
            visibility = View.GONE
        }
        fun renderBody() {
            body.removeAllViews()
            val entries = Subscriptions.all(this)
            val code = Engine.selectedCountryCode
            headerCheck.visibility =
                if (code != null && (code.startsWith("SUB:") || code.startsWith("ONE:"))) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            if (entries.isEmpty()) {
                body.addView(TextView(this).apply {
                    text = "Nothing here yet. Tap + to add a subscription link or a single config."
                    textSize = DesignTokens.Type.Detail
                    setTextColor(palette.onSurfaceVariant)
                    setPadding(dp(DesignTokens.Space.S1), dp(8), dp(DesignTokens.Space.S1), dp(8))
                })
                return
            }
            for (entry in entries) {
                val entryCode = when (entry.kind) {
                    Subscriptions.Kind.SUB -> "SUB:${entry.id}"
                    Subscriptions.Kind.SINGLE -> "ONE:${entry.id}"
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                    setPadding(dp(DesignTokens.Space.S1), dp(8), dp(DesignTokens.Space.S1), dp(8))
                    val states = StateListDrawable()
                    states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                    states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                    background = states
                    contentDescription = when (entry.kind) {
                        Subscriptions.Kind.SUB -> "Use this subscription"
                        Subscriptions.Kind.SINGLE -> "Use this config"
                    }
                    setOnClickListener {
                        when (entry.kind) {
                            Subscriptions.Kind.SUB ->
                                Engine.selectSubscription(this@MainActivity, entry.id)
                            Subscriptions.Kind.SINGLE ->
                                Engine.pickSubscriptionConfig(this@MainActivity, entry.id)
                        }
                        subLabelCode = null
                        session.dismiss()
                        refresh()
                    }
                }
                addPressScale(row)
                val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(TextView(this).apply {
                    text = entry.name
                    textSize = DesignTokens.Type.Body
                    setTextColor(palette.onSurface)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                val detail = when (entry.kind) {
                    Subscriptions.Kind.SUB -> listOf(
                        entry.detail,
                        if (entry.count == 1) "1 config" else "${entry.count} configs",
                    ).filter { it.isNotEmpty() }.joinToString(" \u00b7 ")
                    Subscriptions.Kind.SINGLE -> entry.detail
                }
                if (detail.isNotEmpty()) {
                    texts.addView(TextView(this).apply {
                        text = detail
                        textSize = DesignTokens.Type.Small
                        setTextColor(palette.onSurfaceVariant)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                }
                row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                if (code == entryCode) {
                    row.addView(TextView(this).apply {
                        text = "\u2713"
                        textSize = 17f
                        typeface = rajdhaniBold
                        setTextColor(palette.primary)
                        setPadding(0, 0, dp(DesignTokens.Space.S1), 0)
                    })
                }
                row.addView(TextView(this).apply {
                    text = "\u2715"
                    textSize = 16f
                    gravity = Gravity.CENTER
                    minWidth = dp(DesignTokens.Component.MinTouchDp)
                    minHeight = dp(DesignTokens.Component.MinTouchDp)
                    setTextColor(palette.onSurfaceVariant)
                    contentDescription = "Remove"
                    setOnClickListener {
                        Subscriptions.remove(this@MainActivity, entry.id)
                        subLabelCode = null
                        renderBody()
                        refresh()
                    }
                })
                body.addView(row)
            }
        }
        val chevron = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron)
            setColorFilter(palette.onSurfaceVariant)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Full)
            contentDescription = "Show subscriptions"
        }
        fun toggle() {
            val opening = body.visibility != View.VISIBLE
            if (opening) renderBody()
            body.visibility = if (opening) View.VISIBLE else View.GONE
            chevron.animate().rotation(if (opening) 180f else 0f)
                .setDuration(
                    if (opening) DesignTokens.Motion.ExpandMs
                    else DesignTokens.Motion.CollapseMs,
                )
                .setInterpolator(DesignTokens.Motion.emphasized()).start()
        }
        val plus = FrameLayout(this).apply {
            background = rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Full)
            contentDescription = "Add subscription or config"
            setOnClickListener {
                showAddSubscriptionDialog {
                    // The sheet behind refreshes with the new entry
                    // in view: list open, chevron turned.
                    renderBody()
                    if (body.visibility != View.VISIBLE) toggle()
                    refresh()
                }
            }
        }
        plus.addView(
            glyphView(Glyph.PLUS, palette.onSurfaceVariant),
            FrameLayout.LayoutParams(dp(18), dp(18)).apply { gravity = Gravity.CENTER },
        )
        addPressScale(plus)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
            setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
            states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
            background = states
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = "\uD83D\uDCDA  Subscriptions"
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        texts.addView(TextView(this).apply {
            text = "Your links and single configs, checked first"
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        })
        texts.setOnClickListener { toggle() }
        header.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(headerCheck)
        header.addView(plus, LinearLayout.LayoutParams(dp(32), dp(32)))
        chevron.setOnClickListener { toggle() }
        header.addView(
            chevron,
            LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                leftMargin = dp(DesignTokens.Space.S1)
            },
        )
        // No eager renderBody here: the body starts collapsed, and
        // rendering it paid the whole subscription store load on
        // the menu-open path (user report 2026-12-12). The header
        // check needs only the selected pool code; rows render on
        // first open, as Saved exits already did.
        val selectedCode = Engine.selectedCountryCode
        headerCheck.visibility =
            if (selectedCode != null &&
                (selectedCode.startsWith("SUB:") || selectedCode.startsWith("ONE:"))
            ) {
                View.VISIBLE
            } else {
                View.GONE
            }
        container.addView(header)
        container.addView(body)
        return container
    }

    /**
     * The add dialog: one blank rectangle and three buttons, Paste,
     * Scan and Add (PattNG's MainImportMenu ImportClipboard and
     * ImportQRcode actions, in one dialog instead of a menu, plus
     * the typed link itself). Paste reads the clipboard into the
     * blank, Scan opens the QR scanner and its result lands in the
     * blank, Add hands the blank to Subscriptions.add off the UI
     * thread, since a subscription link is fetched there.
     */
    private fun showAddSubscriptionDialog(onAdded: () -> Unit) {
        val session = SheetSession(0.5f)
        val sheet = session.sheet
        sheet.addView(TextView(this).apply {
            text = "Add subscription"
            textSize = DesignTokens.Type.SheetTitle
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        sheet.addView(TextView(this).apply {
            text = "Paste or scan a subscription link, or a single config link."
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, dp(DesignTokens.Space.S2))
        })
        val blank = EditText(this).apply {
            hint = "Subscription link or config link"
            textSize = DesignTokens.Type.Detail
            gravity = Gravity.TOP or Gravity.START
            setTextColor(palette.onSurface)
            setHintTextColor(palette.onSurfaceVariant)
            background = rounded(palette.surfaceContainer, DesignTokens.Radius.Chip, palette.outlineVariant)
            setPadding(dp(DesignTokens.Space.S2), dp(12), dp(DesignTokens.Space.S2), dp(12))
        }
        sheet.addView(
            blank,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.14f).toInt(),
            ),
        )
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(DesignTokens.Space.S2), 0, 0)
        }
        fun dialogButton(glyph: Glyph, label: String, filled: Boolean, action: () -> Unit): View {
            val button = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                val states = StateListDrawable()
                if (filled) {
                    states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
                    states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
                } else {
                    states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Full))
                    states.addState(intArrayOf(), rounded(palette.surfaceContainer, DesignTokens.Radius.Full, palette.outlineVariant))
                }
                background = states
                contentDescription = label
                setOnClickListener { action() }
            }
            addPressScale(button)
            val tint = if (filled) palette.onPrimary else palette.onSurface
            button.addView(
                glyphView(glyph, tint),
                LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                    rightMargin = dp(DesignTokens.Space.S1)
                },
            )
            button.addView(TextView(this).apply {
                text = label
                textSize = DesignTokens.Type.Body
                typeface = rajdhaniSemiBold
                setTextColor(tint)
            })
            return button
        }
        val paste = dialogButton(Glyph.PASTE, "Paste", filled = false) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip: ClipData? = clipboard.primaryClip
            val text = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
            } else {
                ""
            }
            if (text.isBlank()) {
                toast("Clipboard is empty.")
            } else {
                blank.setText(text.trim())
                blank.setSelection(blank.text.length)
            }
        }
        val scan = dialogButton(Glyph.QR, "Scan", filled = false) {
            pendingScanTarget = blank
            startActivityForResult(Intent(this, QrScanActivity::class.java), reqQrScan)
        }
        lateinit var add: View
        add = dialogButton(Glyph.PLUS, "Add", filled = true) {
            val input = blank.text.toString().trim()
            if (input.isEmpty()) {
                toast("Paste or scan a link first.")
                return@dialogButton
            }
            add.isEnabled = false
            add.alpha = 0.55f
            val appContext = applicationContext
            Thread({
                try {
                    val message = Subscriptions.add(appContext, input)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        subLabelCode = null
                        toast(message)
                        session.dismiss()
                        onAdded()
                    }
                } catch (e: IllegalArgumentException) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        add.isEnabled = true
                        add.alpha = 1f
                        toast(e.message ?: "That link could not be added.")
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        add.isEnabled = true
                        add.alpha = 1f
                        toast("That link could not be added.")
                    }
                }
            }, "wayout-sub-add").start()
        }
        buttons.addView(paste, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        buttons.addView(
            scan,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(DesignTokens.Space.S1)
                rightMargin = dp(DesignTokens.Space.S1)
            },
        )
        buttons.addView(add, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        sheet.addView(buttons)
        session.show()
    }

    /** The dialog and header glyphs, drawn unicolor in the close icon's stroke style. */
    private enum class Glyph { PASTE, QR, PLUS }

    private fun glyphView(glyph: Glyph, tint: Int): View = object : View(this) {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            fun x(fraction: Float) = w * fraction
            fun y(fraction: Float) = h * fraction
            when (glyph) {
                Glyph.PLUS -> {
                    canvas.drawLine(x(0.5f), y(0.18f), x(0.5f), y(0.82f), stroke)
                    canvas.drawLine(x(0.18f), y(0.5f), x(0.82f), y(0.5f), stroke)
                }
                Glyph.PASTE -> {
                    // Clipboard: board with a clip at the top.
                    canvas.drawRoundRect(
                        x(0.22f), y(0.14f), x(0.78f), y(0.92f),
                        x(0.08f), y(0.08f), stroke,
                    )
                    canvas.drawRoundRect(
                        x(0.38f), y(0.06f), x(0.62f), y(0.24f),
                        x(0.06f), y(0.06f), fill,
                    )
                    canvas.drawLine(x(0.36f), y(0.46f), x(0.64f), y(0.46f), stroke)
                    canvas.drawLine(x(0.36f), y(0.64f), x(0.64f), y(0.64f), stroke)
                }
                Glyph.QR -> {
                    // Three finder squares and loose modules.
                    fun finder(left: Float, top: Float) {
                        canvas.drawRoundRect(
                            x(left), y(top), x(left + 0.34f), y(top + 0.34f),
                            x(0.06f), y(0.06f), stroke,
                        )
                        canvas.drawRect(
                            x(left + 0.11f), y(top + 0.11f),
                            x(left + 0.23f), y(top + 0.23f), fill,
                        )
                    }
                    finder(0.08f, 0.08f)
                    finder(0.58f, 0.08f)
                    finder(0.08f, 0.58f)
                    canvas.drawRect(x(0.58f), y(0.58f), x(0.70f), y(0.70f), fill)
                    canvas.drawRect(x(0.80f), y(0.58f), x(0.92f), y(0.70f), fill)
                    canvas.drawRect(x(0.58f), y(0.80f), x(0.70f), y(0.92f), fill)
                    canvas.drawRect(x(0.80f), y(0.80f), x(0.92f), y(0.92f), fill)
                }
            }
        }
    }

    private fun countryRow(session: SheetSession, code: String?, label: String, sub: String?): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
            setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
            states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
            background = states
            setOnClickListener {
                Engine.setCountry(this@MainActivity, code)
                session.dismiss()
                refresh()
            }
        }
        addPressScale(row)
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = label
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
        })
        if (sub != null) {
            texts.addView(TextView(this).apply {
                text = sub
                textSize = DesignTokens.Type.Small
                setTextColor(palette.onSurfaceVariant)
            })
        }
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (Engine.selectedCountryCode == code) {
            row.addView(TextView(this).apply {
                text = "✓"
                textSize = 17f
                typeface = rajdhaniBold
                setTextColor(palette.primary)
            })
        }
        return row
    }

    // ------------------------------------------------------- history sheet

    /**
     * The session steps sheet: the plain-words semi-log of everything
     * the status line has shown this session, in order. It reads
     * Engine's narration history, which is recorded inside the same
     * narration funnel, so the sheet can never tell a different story
     * than the line did. The exported technical log and its Share
     * action are a separate thing and do not change.
     */
    private fun showHistorySheet() {
        // Opens below the shared sheet maximum; the handle drags
        // up to grow it to exactly that height, down to shrink
        // back and then close.
        val session = SheetSession(DesignTokens.Component.SheetDefaultFraction, DesignTokens.Component.SheetMaxFraction)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(sheetTitle("Session steps"))
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Bottom reserve for the last row: the sheet's own bottom
            // padding plus its corner radius, so the newest entry and
            // its icon can sit fully above the sheet's bottom edge.
            // The list is inside the scroll view's child, so the
            // auto-scroll to the bottom (fullScroll) lands on this
            // padded end and the last row ends fully in view.
            setPadding(0, 0, 0, dp(DesignTokens.Space.S1))
        }
        content.addView(list)
        historySession = session
        historyList = list
        historyRendered = emptyList()
        historyScroll = finishSheet(session, content)
        session.onDismissed = {
            if (historySession === session) {
                historySession = null
                historyList = null
                historyScroll = null
                historyRendered = emptyList()
            }
        }
        updateOpenHistorySheet()
        historyScroll?.post { historyScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    /**
     * While the Session steps sheet is open, keeps it live: steps the
     * narration recorded since the last render are appended (a full
     * rebuild only when the bounded history window slid past the
     * rendered prefix), and the list stays pinned to the newest entry.
     * Called from refresh(), the same cadence that updates the pill.
     */
    private fun updateOpenHistorySheet() {
        val list = historyList ?: return
        if (historySession == null) return
        val steps = Engine.narrationHistory
        if (steps == historyRendered) return
        val appendOnly = steps.size > historyRendered.size &&
            steps.subList(0, historyRendered.size) == historyRendered
        if (appendOnly) {
            // The empty-state line is the list's only child when
            // nothing had happened yet; it goes before the first row.
            if (historyRendered.isEmpty()) list.removeAllViews()
            for (i in historyRendered.size until steps.size) {
                list.addView(stepRow(steps[i], historyTimeFormat))
            }
        } else {
            list.removeAllViews()
            if (steps.isEmpty()) {
                list.addView(TextView(this).apply {
                    text = "Nothing yet this session."
                    textSize = DesignTokens.Type.Body
                    setTextColor(palette.onSurfaceVariant)
                    setPadding(0, dp(DesignTokens.Space.S2), 0, 0)
                })
            } else {
                for (step in steps) list.addView(stepRow(step, historyTimeFormat))
            }
        }
        historyRendered = steps
        historyScroll?.post { historyScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun stepRow(step: NarrationStep, timeFormat: SimpleDateFormat): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(7))
        }
        row.addView(
            ImageView(this).apply {
                setImageResource(stepIcon(step.kind))
                setColorFilter(stepTint(step))
            },
            LinearLayout.LayoutParams(dp(22), dp(22)),
        )
        row.addView(TextView(this).apply {
            text = timeFormat.format(Date(step.atMs))
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
            setPadding(dp(DesignTokens.Space.S1), 0, dp(DesignTokens.Space.S1), 0)
            runCatching { fontFeatureSettings = "tnum" }
        })
        row.addView(
            TextView(this).apply {
                text = step.text
                textSize = DesignTokens.Type.Detail
                setTextColor(palette.onSurface)
                setLineSpacing(0f, 1.2f)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        return row
    }

    private fun stepIcon(kind: StepKind): Int = when (kind) {
        StepKind.ENTRY -> R.drawable.ic_step_entry
        StepKind.LIST -> R.drawable.ic_step_list
        StepKind.TEST -> R.drawable.ic_step_test
        StepKind.POOL -> R.drawable.ic_step_pool
        StepKind.PROOF -> R.drawable.ic_step_proof
        StepKind.CHAIN -> R.drawable.ic_step_chain
        StepKind.CLEAN -> R.drawable.ic_step_clean
        StepKind.NET -> R.drawable.ic_step_net
        StepKind.STATE -> R.drawable.ic_step_state
        StepKind.WARN -> R.drawable.ic_step_warn
    }

    /** Success and recovery green, warnings amber, failures the error color, progress the accent or the quiet variant. */
    private fun stepTint(step: NarrationStep): Int = when (step.tone) {
        StepTone.GOOD -> palette.connectedGreen
        StepTone.WARN -> Cleanness.gradientColors()[1]
        StepTone.BAD -> palette.error
        StepTone.NEUTRAL -> when (step.kind) {
            StepKind.ENTRY, StepKind.LIST, StepKind.TEST, StepKind.PROOF -> palette.primary
            else -> palette.onSurfaceVariant
        }
    }

    // ------------------------------------------------------- cleanness sheet

    /**
     * Bettbox's IP detail sheet, copied in structure and adapted at the
     * seams (named adaptations): its panel tiles (sheet.dart
     * panelTileDecoration: radius 20, surfaceContainerHigh in a sheet,
     * outlineVariant hairline), its score block (widgets/ip_risk.dart
     * IpRiskScore: label over a bold number with a muted / 100, the
     * risk level as a tinted pill at the right, the gradient bar, the
     * level words at both ends), its checks (IpRiskChecks: one card,
     * group labels, a wrap of tinted chips, hit bold on a tint, clear
     * quiet on a 5% wash, the home broadband chip green), its info
     * cells (_buildRiskInfo: muted label over a semibold value, country
     * and province/city as two columns, organization and ASN joined,
     * ISP hidden when it repeats the organization), its stat tile for
     * the IP (icon in a 12% tinted circle beside label and value), its
     * right aligned source line (IpRiskSource), and its 300ms fade
     * switcher, here a staggered fade and rise per card.
     *
     * Adaptations: the number is WayOut's safety score (100 minus the
     * fraud score, the gauge-unity ruling) so the gradient runs red to
     * green and the fraud score rides small under the risk pill; type
     * is Rajdhani for headings and metrics; spacing and padding are
     * screen fractions; chips are full pills with unicolor icon signs
     * (the app's own check and warning glyphs) instead of Flutter
     * icons; unknown-check text stays onSurfaceVariant for contrast
     * where Bettbox uses outline; the score card carries a subtle
     * radial wash in the score color, theme aware (a whisper on pure
     * black, so AMOLED stays black); the hero number counts up and
     * the bar sweeps with it on the M3 emphasized-decelerate curve,
     * both instant when animators are off.
     *
     * Not connected: the sheet says so plainly. Connected but
     * unscored: it says so and offers Check now, Bettbox's
     * force-refresh through the chain.
     */
    private fun showCleannessSheet() {
        // Opens at the shared default height; the handle drags up
        // to the shared maximum, down to shrink and then
        // close. The sheet itself is already edge to edge
        // (SheetSession).
        val session = SheetSession(
            DesignTokens.Component.SheetDefaultFraction,
            DesignTokens.Component.SheetMaxFraction,
        )
        val sheet = session.sheet
        // Fraction padding, wider cards than the other sheets (user
        // ruling, 2026-12-10): 4% of the width each side.
        sheet.setPadding(pctW(0.04f), 0, pctW(0.04f), pctH(0.02f))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        if (Engine.phase != Engine.Phase.CONNECTED) {
            content.addView(sheetTitle("IP information"))
            val card = cleanCard()
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(iconChip(R.drawable.ic_step_clean, palette.primary))
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pctW(0.035f), 0, 0, 0)
            }
            texts.addView(TextView(this).apply {
                text = "Not connected"
                textSize = DesignTokens.Type.Status
                typeface = rajdhaniBold
                setTextColor(palette.onSurface)
            })
            texts.addView(TextView(this).apply {
                text = "Connect first. The exit's IP information appears here."
                textSize = DesignTokens.Type.Detail
                setTextColor(palette.onSurfaceVariant)
                setLineSpacing(0f, 1.25f)
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(row)
            content.addView(card, topMarginParams())
            finishSheet(session, content)
            staggerIn(content)
            return
        }

        val risk = Engine.exitRisk
        if (risk == null) {
            if (Engine.exitIp.isNotEmpty()) content.addView(ipCard(Engine.exitIp))
            val card = cleanCard()
            val unscoredNote = TextView(this).apply {
                text = "This exit has not been scored yet."
                textSize = DesignTokens.Type.Body
                typeface = rajdhaniSemiBold
                setTextColor(palette.onSurface)
            }
            card.addView(unscoredNote)
            val checkNow = Button(this).apply {
                text = "Check now"
                textSize = DesignTokens.Type.Body
                typeface = rajdhaniBold
                isAllCaps = false
                setTextColor(palette.onPrimary)
                val states = StateListDrawable()
                states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
                states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
                background = RippleDrawable(ColorStateList.valueOf(Color.argb(64, 255, 255, 255)), states, rounded(Color.WHITE, DesignTokens.Radius.Full))
                setOnClickListener {
                    Engine.checkCleannessNow()
                    // Stay and show the work: the button disables
                    // and the sheet reopens with the score when it
                    // lands. The wait is bounded near the engine's
                    // own proof timeout, then the button returns.
                    isEnabled = false
                    text = "Checking..."
                    unscoredNote.text = "Checking this exit through the connection."
                    var tries = 0
                    val poll = object : Runnable {
                        override fun run() {
                            if (!isAttachedToWindow) return
                            tries++
                            when {
                                Engine.exitRisk != null -> {
                                    session.dismiss()
                                    showCleannessSheet()
                                }
                                Engine.phase != Engine.Phase.CONNECTED || tries >= 30 -> {
                                    isEnabled = true
                                    text = "Check now"
                                    unscoredNote.text = "No score came back. This exit has not been scored yet."
                                }
                                else -> handler.postDelayed(this, 700)
                            }
                        }
                    }
                    handler.postDelayed(poll, 700)
                }
            }
            addPressScale(checkNow)
            card.addView(
                checkNow,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(DesignTokens.Component.MinTouchDp + 4)).apply {
                    setMargins(0, pctH(0.016f), 0, 0)
                },
            )
            content.addView(card, topMarginParams())
            finishSheet(session, content)
            staggerIn(content)
            return
        }

        content.addView(ipCard(risk.ip))
        content.addView(scoreCard(risk), topMarginParams())
        addCheckGroups(content, risk)
        content.addView(infoCard(risk), topMarginParams())
        // Bettbox's IpRiskSource: right aligned, small, quiet.
        content.addView(TextView(this).apply {
            text = "Source: Scamalytics"
            textSize = DesignTokens.Type.Small
            gravity = Gravity.END
            setTextColor(palette.onSurfaceVariant)
            alpha = 0.8f
            setPadding(0, pctH(0.012f), pctW(0.01f), 0)
        })
        finishSheet(session, content)
        staggerIn(content)
    }

    private fun finishSheet(session: SheetSession, content: LinearLayout): ScrollView {
        val scroll = SheetScrollView(session).apply { addView(content) }
        session.sheet.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        session.show()
        return scroll
    }

    private fun sheetTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = DesignTokens.Type.SheetTitle
        typeface = rajdhaniBold
        setTextColor(palette.onSurface)
    }

    private fun withTopMargin(view: View, marginDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, dp(marginDp), 0, 0)
        }

    /** Card spacing as a screen fraction, Bettbox's 8 gap grown to the sheet's rhythm. */
    private fun topMarginParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, pctH(0.014f), 0, 0)
        }

    private fun alphaOf(color: Int, alpha: Float): Int =
        Color.argb((alpha * 255).roundToInt(), Color.red(color), Color.green(color), Color.blue(color))

    /**
     * Bettbox's _tone: a data color's lightness clamped for the theme.
     * Bettbox clamps 0.66 dark and 0.38 light; adapted to 0.72 and
     * 0.24, the values where every point of the green to red gradient
     * clears 4.5:1 as text on the card and on its own 16% chip tint
     * in Obsidian, Daylight and AMOLED alike (checked numerically;
     * Bettbox's light amber sits near 2.4:1 on the tint).
     */
    private fun toneOf(color: Int): Int {
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        var lightness = (max + min) / 2f
        val delta = max - min
        val saturation = when {
            delta == 0f -> 0f
            lightness > 0.5f -> delta / (2f - max - min)
            else -> delta / (max + min)
        }
        var hue = when {
            delta == 0f -> 0f
            max == r -> ((g - b) / delta) % 6f
            max == g -> (b - r) / delta + 2f
            else -> (r - g) / delta + 4f
        } * 60f
        if (hue < 0f) hue += 360f
        lightness = if (darkMode) lightness.coerceAtLeast(0.72f) else lightness.coerceAtMost(0.24f)
        val chroma = (1f - kotlin.math.abs(2f * lightness - 1f)) * saturation
        val x = chroma * (1f - kotlin.math.abs((hue / 60f) % 2f - 1f))
        val m = lightness - chroma / 2f
        val (rr, gg, bb) = when {
            hue < 60f -> Triple(chroma, x, 0f)
            hue < 120f -> Triple(x, chroma, 0f)
            hue < 180f -> Triple(0f, chroma, x)
            hue < 240f -> Triple(0f, x, chroma)
            hue < 300f -> Triple(x, 0f, chroma)
            else -> Triple(chroma, 0f, x)
        }
        return Color.rgb(
            ((rr + m) * 255).roundToInt().coerceIn(0, 255),
            ((gg + m) * 255).roundToInt().coerceIn(0, 255),
            ((bb + m) * 255).roundToInt().coerceIn(0, 255),
        )
    }

    /** Letterspaced caps eyebrow, the sheet's label voice. */
    private fun eyebrow(text: String, color: Int = palette.onSurfaceVariant): TextView = TextView(this).apply {
        this.text = text
        textSize = DesignTokens.Type.Label
        typeface = rajdhaniBold
        letterSpacing = 0.14f
        setTextColor(color)
    }

    /**
     * Bettbox's panel tile in this app's tokens: radius 20,
     * surfaceContainerHigh (on AMOLED the barely lifted chip tone, so
     * the card separates from true black), outlineVariant hairline at
     * Bettbox's alpha (0.4 dark, 0.8 light), fraction padding, a soft
     * shadow in light only. With [glowColor], a subtle radial wash of
     * that color from the top corner sits over the tile, clipped to
     * the corners; pure black gets only a whisper of it.
     */
    private fun cleanCard(glowColor: Int? = null): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pctW(0.042f), pctH(0.017f), pctW(0.042f), pctH(0.017f))
        val tile = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(20).toFloat()
            setColor(palette.surfaceContainerHigh)
            setStroke(dp(1), alphaOf(palette.outlineVariant, if (darkMode) 0.9f else 0.8f))
        }
        background = if (glowColor == null) {
            tile
        } else {
            val pureBlack = palette.surface == Color.BLACK
            val glowAlpha = when {
                pureBlack -> 30
                darkMode -> 44
                else -> 30
            }
            val wash = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = resources.displayMetrics.widthPixels * 0.85f
                setGradientCenter(0.16f, 0f)
                colors = intArrayOf(
                    Color.argb(glowAlpha, Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor)),
                    Color.TRANSPARENT,
                )
            }
            android.graphics.drawable.LayerDrawable(arrayOf(tile, wash))
        }
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(20).toFloat())
            }
        }
        clipToOutline = true
        elevation = if (darkMode) 0f else dp(2).toFloat()
    }

    /** Bettbox's stat tile icon: the glyph full strength in its own color at 12% in a circle. */
    private fun iconChip(iconRes: Int, color: Int): FrameLayout {
        val chipSize = pctW(0.098f).coerceAtLeast(dp(36))
        val glyphSize = pctW(0.052f).coerceAtLeast(dp(19))
        return FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(alphaOf(color, 0.12f))
                setStroke(dp(1), alphaOf(color, 0.35f))
            }
            layoutParams = LinearLayout.LayoutParams(chipSize, chipSize)
            addView(
                ImageView(this@MainActivity).apply {
                    setImageResource(iconRes)
                    setColorFilter(color)
                },
                FrameLayout.LayoutParams(glyphSize, glyphSize, Gravity.CENTER),
            )
        }
    }

    /**
     * Bettbox's fade switcher as a stagger: each card fades and rises
     * a short fraction into place, 50ms apart on the M3 ladder, over
     * the expand duration with the emphasized-decelerate curve.
     * Instant when animators are off.
     */
    private fun staggerIn(content: LinearLayout) {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        val risePx = pctH(0.012f).toFloat()
        content.post {
            for (i in 0 until content.childCount) {
                val child = content.getChildAt(i)
                if (child.visibility == View.GONE) continue
                child.alpha = 0f
                child.translationY = risePx
                child.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay(i * 50L)
                    .setDuration(DesignTokens.Motion.ExpandMs)
                    .setInterpolator(DesignTokens.Motion.emphasizedDecelerate())
                    .start()
            }
        }
    }

    /** Bettbox's IP stat tile: tinted icon circle, eyebrow, bold value. */
    private fun ipCard(ip: String): View {
        val card = cleanCard()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(iconChip(R.drawable.ic_step_clean, palette.primary))
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pctW(0.035f), 0, 0, 0)
        }
        texts.addView(eyebrow("IP ADDRESS"))
        texts.addView(TextView(this).apply {
            text = ip
            textSize = 20f
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextIsSelectable(true)
            setPadding(0, dp(1), 0, 0)
            runCatching { fontFeatureSettings = "tnum" }
        })
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(row)
        return card
    }

    private fun scoreCard(risk: Cleanness.Result): View {
        // The SAME safety meter as the main screen's bar (the user's
        // gauge-unity ruling): the safety value, higher is safer, the
        // same reversed gradient (red at the left, green at the
        // right), the marker at the safety percent in the same score
        // color the main bar uses. There is no second, opposite meter.
        // Bettbox's score block around it: eyebrow over the hero
        // number, risk pill at the right, bar, level words at the ends.
        val safety = risk.percent
        val scoreColor = Cleanness.scoreColor(risk.fraudScore)
        val tone = toneOf(scoreColor)
        val card = cleanCard(glowColor = scoreColor)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(eyebrow("SAFETY SCORE"))
        val numberRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val number = TextView(this).apply {
            text = safety.toString()
            textSize = 56f
            typeface = rajdhaniBold
            setTextColor(tone)
            includeFontPadding = false
            runCatching { fontFeatureSettings = "tnum" }
        }
        numberRow.addView(number)
        numberRow.addView(TextView(this).apply {
            text = " / 100"
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniSemiBold
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, 0, 0, dp(9))
            runCatching { fontFeatureSettings = "tnum" }
        })
        left.addView(numberRow)
        head.addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        // The risk level as Bettbox's tinted pill, popped: tint fill,
        // hairline of the same color, bold toned text. The fraud
        // score rides small under it, so both readings are present
        // and the hero stays the safety number.
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        right.addView(TextView(this).apply {
            text = when (risk.level) {
                Cleanness.Level.LOW -> "Low risk"
                Cleanness.Level.MEDIUM -> "Medium risk"
                Cleanness.Level.HIGH -> "High risk"
                Cleanness.Level.VERY_HIGH -> "Very high risk"
            }
            textSize = DesignTokens.Type.Detail
            typeface = rajdhaniBold
            setTextColor(tone)
            setPadding(dp(DesignTokens.Space.S1 + 4), dp(6), dp(DesignTokens.Space.S1 + 4), dp(6))
            background = rounded(alphaOf(scoreColor, 0.16f), DesignTokens.Radius.Full, alphaOf(scoreColor, 0.5f))
        })
        right.addView(TextView(this).apply {
            text = "Fraud score ${risk.fraudScore}"
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
            gravity = Gravity.END
            setPadding(0, dp(6), dp(2), 0)
            runCatching { fontFeatureSettings = "tnum" }
        })
        head.addView(right)
        card.addView(head)
        // The shared gradient bar builder, with the main bar's exact
        // arrangement: the reversed gradient, safety colors at their
        // true positions, clipped at the safety value, ring marker
        // there.
        val bar = GradientBar(Cleanness.gradientColors().reversedArray())
        card.addView(
            bar.root,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(DesignTokens.Component.BarHeightDp),
            ).apply { setMargins(0, pctH(0.015f), 0, 0) },
        )
        val ends = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
        }
        ends.addView(TextView(this).apply {
            text = "High risk"
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        ends.addView(TextView(this).apply {
            text = "Low risk"
            textSize = DesignTokens.Type.Small
            gravity = Gravity.END
            setTextColor(palette.onSurfaceVariant)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(ends)
        // The hero lands: the number counts up and the bar sweeps to
        // the safety value together, once, on the sheet's own enter
        // duration. Reduced motion sets the final state at once.
        if (ValueAnimator.areAnimatorsEnabled()) {
            number.text = "0"
            bar.setValue(0f, scoreColor)
            card.post {
                ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = DesignTokens.Motion.SheetEnterMs
                    startDelay = 100L
                    interpolator = DesignTokens.Motion.emphasizedDecelerate()
                    addUpdateListener { animator ->
                        if (!card.isAttachedToWindow) {
                            cancel()
                            return@addUpdateListener
                        }
                        val f = animator.animatedValue as Float
                        number.text = (safety * f).roundToInt().toString()
                        bar.setValue(safety / 100f * f, scoreColor)
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            number.text = safety.toString()
                            bar.setValue(safety / 100f, scoreColor)
                        }
                    })
                    start()
                }
            }
        } else {
            bar.setValue(safety / 100f, scoreColor)
        }
        return card
    }

    /**
     * Bettbox's IpRiskChecks in one card: the three groups stacked,
     * each an eyebrow with its verdict at the right (flagged count in
     * the hit tone, Clear quiet, Residential green), then the chip
     * wrap. Hairlines between groups.
     */
    private fun addCheckGroups(content: LinearLayout, risk: Cleanness.Result) {
        val groups = listOf(
            "datacenter" to "Hosting or proxy",
            "blacklist" to "Blacklist flags",
            "proxy" to "Proxy type",
        )
        // Bettbox's hit color: the error color when the score is over 10,
        // else its pinned amber (the gradient's middle stop).
        val hitColor = if (risk.fraudScore > 10) palette.error else Cleanness.gradientColors()[1]
        val present = groups.map { (group, title) ->
            Triple(group, title, risk.checks.filter { it.group == group })
        }.filter { (group, _, checks) ->
            checks.isNotEmpty() || (group == "datacenter" && risk.homeBroadband)
        }
        if (present.isEmpty()) return
        val card = cleanCard()
        for ((index, entry) in present.withIndex()) {
            val (group, title, checks) = entry
            val isHomeCase = group == "datacenter" && risk.homeBroadband
            if (index > 0) {
                card.addView(
                    View(this).apply { setBackgroundColor(alphaOf(palette.outlineVariant, 0.7f)) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                        setMargins(0, pctH(0.015f), 0, pctH(0.015f))
                    },
                )
            }
            val headRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            headRow.addView(
                eyebrow(title.uppercase(Locale.US)),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            val hits = checks.count { it.hit == true }
            headRow.addView(TextView(this).apply {
                text = when {
                    isHomeCase -> "Residential"
                    hits > 0 -> "$hits flagged"
                    else -> "Clear"
                }
                textSize = DesignTokens.Type.Small
                typeface = rajdhaniBold
                setTextColor(
                    when {
                        isHomeCase -> toneOf(Cleanness.scoreColor(0))
                        hits > 0 -> toneOf(hitColor)
                        else -> palette.onSurfaceVariant
                    },
                )
                runCatching { fontFeatureSettings = "tnum" }
            })
            card.addView(headRow)
            // Bettbox's wrap: 6 spacing both ways.
            val flow = FlowLayout(this).apply {
                horizontalGap = dp(6)
                verticalGap = dp(6)
                setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
            }
            if (isHomeCase) {
                flow.addView(checkChip("Premium Residential IP", Cleanness.scoreColor(0), hit = true, home = true))
            } else {
                for (check in checks) {
                    flow.addView(checkChip(check.name, hitColor, hit = check.hit))
                }
            }
            card.addView(flow)
        }
        content.addView(card, topMarginParams())
    }

    /**
     * One check chip, Bettbox's tint logic popped to a pill: a hit is
     * bold toned text on its color at 16% with a hairline of the same
     * color and the warning sign; clear is quiet variant text on a 5%
     * wash with the check sign; unknown keeps the wash and a question
     * sign. Signs are unicolor, tinted with the chip's own color.
     */
    private fun checkChip(label: String, hitColor: Int, hit: Boolean?, home: Boolean = false): View {
        val signColor: Int
        val textColor: Int
        val fill: Int
        val stroke: Int
        when {
            home -> {
                signColor = toneOf(hitColor)
                textColor = toneOf(hitColor)
                fill = alphaOf(hitColor, 0.16f)
                stroke = alphaOf(hitColor, 0.5f)
            }
            hit == true -> {
                signColor = toneOf(hitColor)
                textColor = toneOf(hitColor)
                fill = alphaOf(hitColor, 0.16f)
                stroke = alphaOf(hitColor, 0.5f)
            }
            hit == false -> {
                signColor = palette.onSurfaceVariant
                textColor = palette.onSurfaceVariant
                fill = alphaOf(palette.onSurface, 0.05f)
                stroke = alphaOf(palette.outlineVariant, 0.7f)
            }
            else -> {
                signColor = palette.outline
                textColor = palette.onSurfaceVariant
                fill = alphaOf(palette.onSurface, 0.05f)
                stroke = alphaOf(palette.outlineVariant, 0.7f)
            }
        }
        val chip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), dp(6), dp(11), dp(6))
            background = rounded(fill, DesignTokens.Radius.Full, stroke)
        }
        if (hit == null && !home) {
            chip.addView(TextView(this).apply {
                text = "?"
                textSize = DesignTokens.Type.Detail
                typeface = rajdhaniBold
                setTextColor(signColor)
                includeFontPadding = false
            })
        } else {
            chip.addView(
                ImageView(this).apply {
                    setImageResource(if (hit == true && !home) R.drawable.ic_step_warn else R.drawable.ic_check)
                    setColorFilter(signColor)
                },
                LinearLayout.LayoutParams(dp(14), dp(14)),
            )
        }
        chip.addView(TextView(this).apply {
            text = label
            textSize = DesignTokens.Type.Detail
            if (hit == true || home) typeface = rajdhaniBold
            setTextColor(textColor)
            setPadding(dp(5), 0, 0, 0)
        })
        return chip
    }

    /**
     * Bettbox's _buildRiskInfo cells: eyebrow label over a semibold
     * value, country and province/city as two weighted columns, then
     * organization / ASN, ISP when it differs, and hostname, each
     * full width under a hairline. No cells, no card.
     */
    private fun infoCard(risk: Cleanness.Result): View {
        fun cell(label: String, value: String): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(eyebrow(label.uppercase(Locale.US)))
            addView(TextView(this@MainActivity).apply {
                text = value
                textSize = DesignTokens.Type.Detail
                typeface = rajdhaniSemiBold
                setTextColor(palette.onSurface)
                setLineSpacing(0f, 1.2f)
                setTextIsSelectable(true)
                setPadding(0, dp(2), 0, 0)
                runCatching { fontFeatureSettings = "tnum" }
            })
        }
        val countryLabel = when {
            risk.countryName != null && risk.countryCode != null ->
                "${Countries.flagOf(risk.countryCode)} ${risk.countryName}"
            risk.countryName != null -> risk.countryName
            risk.countryCode != null -> "${Countries.flagOf(risk.countryCode)} ${Countries.nameOf(risk.countryCode)}"
            else -> null
        }
        val provinceCity = listOfNotNull(risk.region, risk.city)
            .distinct().joinToString(" · ")
        val orgAsn = listOfNotNull(risk.organization, risk.asn).joinToString(" · ")
        // Bettbox hides the ISP row when it repeats the organization.
        val isp = risk.isp?.takeIf { it != risk.organization }
        val hasAny = countryLabel != null || provinceCity.isNotEmpty() ||
            orgAsn.isNotEmpty() || isp != null || risk.hostname != null
        val card = cleanCard()
        if (!hasAny) {
            card.visibility = View.GONE
            return card
        }
        var first = true
        fun addBlock(block: View) {
            if (!first) {
                card.addView(
                    View(this).apply { setBackgroundColor(alphaOf(palette.outlineVariant, 0.7f)) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                        setMargins(0, pctH(0.013f), 0, pctH(0.013f))
                    },
                )
            }
            first = false
            card.addView(block)
        }
        if (countryLabel != null && provinceCity.isNotEmpty()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            row.addView(
                cell("Country", countryLabel),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            row.addView(
                cell("Province / City", provinceCity).apply { setPadding(pctW(0.04f), 0, 0, 0) },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addBlock(row)
        } else {
            if (countryLabel != null) addBlock(cell("Country", countryLabel))
            if (provinceCity.isNotEmpty()) addBlock(cell("Province / City", provinceCity))
        }
        if (orgAsn.isNotEmpty()) addBlock(cell("Organization / ASN", orgAsn))
        if (isp != null) addBlock(cell("ISP", isp))
        if (risk.hostname != null) addBlock(cell("Hostname", risk.hostname))
        return card
    }

    // ---------------------------------------------------------------- misc

    private fun toggle() {
        // Decor first, job behind it: the key repaints in this same
        // press, reading Connect and off after a disconnect press,
        // Disconnect and connecting after a connect press. The
        // engine phase catches up in the background, the UI never
        // waits for it. A second press reads the painted state, so
        // it reverses instantly too.
        val shown = optimisticPhase ?: Engine.phase
        val active = shown != Engine.Phase.OFF && shown != Engine.Phase.FAILED
        optimisticPhase = if (active) Engine.Phase.OFF else Engine.Phase.ENTRY
        optimisticAtMs = android.os.SystemClock.elapsedRealtime()
        refresh()
        if (active) {
            startService(Intent(this, WayOutVpnService::class.java).setAction(WayOutVpnService.ACTION_STOP))
            return
        }
        // Proxy only needs no VPN permission, PattNG mode road.
        val prepare = if (Engine.isVpnMode(this)) VpnService.prepare(this) else null
        if (prepare != null) {
            startActivityForResult(prepare, 1)
        } else {
            startEngine()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqQrScan) {
            // PattNG's SCAN_RESULT lands in the add dialog's blank.
            val target = pendingScanTarget
            pendingScanTarget = null
            val text = data?.getStringExtra("SCAN_RESULT")
            if (resultCode == RESULT_OK && target != null && !text.isNullOrEmpty()) {
                target.setText(text.trim())
                target.setSelection(target.text.length)
            }
            return
        }
        if (requestCode == 1 && resultCode == RESULT_OK) {
            startEngine()
        } else if (requestCode == 1) {
            // Permission refused: the painted connecting state was
            // never real, hand paint back to the engine phase.
            optimisticPhase = null
            refresh()
        }
    }

    private fun startEngine() {
        requestNotificationsIfNeeded()
        val intent = Intent(this, WayOutVpnService::class.java).setAction(WayOutVpnService.ACTION_START)
        startForegroundService(intent)
    }

    private fun shareLog() {
        // The export reads, redacts and writes a file; that work
        // runs off the UI thread and only the chooser opens here,
        // so a slow disk cannot freeze the screen behind the tap.
        val appContext = applicationContext
        Thread({
            val file = LivingLog.exportFile(appContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Share log"))
            }
        }, "wayout-share-log").start()
    }
}
