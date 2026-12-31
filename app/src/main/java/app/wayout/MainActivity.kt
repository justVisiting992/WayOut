// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.Keyframe
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityManager
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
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
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.Spanned
import android.text.TextPaint
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ImageSpan
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.OverScroller
import android.text.TextUtils
import android.util.TypedValue
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import app.wayout.engine.safeBoolean
import app.wayout.engine.AetherSupervisor
import app.wayout.engine.Announcement
import app.wayout.engine.AnnouncementPrefs
import app.wayout.engine.Announcements
import app.wayout.engine.Cleanness
import app.wayout.engine.Connections
import app.wayout.engine.CoreManager
import app.wayout.engine.Engine
import app.wayout.engine.EntryEndpointHistoryPolicy
import app.wayout.engine.GeoAssets
import app.wayout.engine.GpsSpoof
import app.wayout.engine.GpsSpoofPolicy
import app.wayout.engine.LanSharingPolicy
import app.wayout.engine.LivingLog
import app.wayout.engine.ManualRouting
import app.wayout.engine.NarrationStep
import app.wayout.engine.SavedExits
import app.wayout.engine.SpeedTest
import app.wayout.engine.Subscriptions
import app.wayout.engine.UpdateCheckResult
import app.wayout.engine.UpdateCheckPolicy
import app.wayout.engine.UpdateChecker
import app.wayout.engine.UpdateInfo
import app.wayout.engine.ReleaseNotes
import app.wayout.engine.UpdatePrefs
import app.wayout.engine.formatBytes
import app.wayout.engine.formatRate
import app.wayout.engine.StepKind
import app.wayout.engine.StepTone
import app.wayout.proxy.Countries
import app.wayout.proxy.CountryCoordinates
import app.wayout.proxy.ListSeed
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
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
 * The serving config's identity is not displayed on this screen:
 * the user sees the exit's country, IP, latency and cleanness. The
 * one exception is the speed test sheet's Exit Node row, which
 * shows the serving config's name as Bettbox's sheet does.
 *
 * All styling comes from DesignTokens, rebuilt on Material 3 with
 * accents and Material You dynamic color: roles, type scale, shape scale,
 * state layers and emphasized motion. Nothing is left to theme
 * defaults: an unstyled button rendered invisible on the user's phone
 * once, and that bug does not come back.
 *
 * Sheets are M3 modal bottom sheets (SheetSession): they rise with the
 * emphasized easing while the scrim fades in, the drag handle actually
 * drags (item 5), and EVERY dismissal, drag, scrim tap, back press,
 * selection or programmatic, animates out the same way.
 *
 * File map, top to bottom: fields and overlay preservation,
 * insets and sizing, onCreate building the one screen,
 * lifecycle, rings and press, notifications, styling helpers,
 * traffic graph and gauge, refresh (Engine state to pixels),
 * sheet and center-panel machinery, share and about panels,
 * updates and announcements, settings, country with saved
 * exits and subscriptions, history, speed test, cleanness,
 * always-on, power toggle, companion preserved state.
 *
 * State flow invariant: Engine owns connection truth; this
 * activity only paints it (refresh, apparentPhase) and sends
 * power intent to WayOutVpnService. The optimistic press
 * paint is decor, never engine state. Rotation, theme and
 * language switches recreate the activity: the session lives
 * in Engine and the service, open overlays and staged values
 * ride the companion preserved store, and a real dismissal
 * clears its preserved copy. Palette is resolved once per
 * recreation from mode, pure black and accent (dynamic color
 * only under the Material You accent), so every surface,
 * sheets and panels included, reads the same palette.
 * Persian is RTL by locale direction on every window root,
 * with Vazirmatn; Latin jargon runs stay LTR inside it.
 * Background work here (ticker, polls, prewarm) is light and
 * stops with the activity: live traffic outranks decor.
 */

class MainActivity : Activity() {
    private lateinit var palette: DesignTokens.Palette
    // Rajdhani, Asha's display font: headings, labels, metrics.
    // Body prose stays platform sans for legibility. In Persian
    // the same display spots take Vazirmatn (user order
    // 2026-12-13): Rajdhani has no Persian glyphs, and mixing
    // fallback Persian into Rajdhani Latin reads broken. The
    // wordmark keeps Rajdhani through wordmarkFont below.
    // Display face per language: Persian Vazirmatn, Chinese
    // and Russian the platform sans bold (Rajdhani carries no
    // CJK or Cyrillic glyphs, fallback mixing reads broken),
    // English Rajdhani.
    private val rajdhaniBold: Typeface by lazy {
        when {
            L10n.isFa -> resources.getFont(R.font.vazirmatn_bold)
            L10n.usesPlatformSans -> Typeface.DEFAULT_BOLD
            else -> resources.getFont(R.font.rajdhani_bold)
        }
    }
    private val rajdhaniSemiBold: Typeface by lazy {
        when {
            L10n.isFa -> resources.getFont(R.font.vazirmatn_medium)
            L10n.usesPlatformSans -> Typeface.DEFAULT_BOLD
            else -> resources.getFont(R.font.rajdhani_semibold)
        }
    }
    private val wordmarkFont: Typeface by lazy { resources.getFont(R.font.rajdhani_bold) }
    // Text fields wear the body font of the app language. The
    // password variation otherwise falls back to a platform
    // face and forces its hint left in Persian.
    private val bodyFont: Typeface by lazy {
        if (L10n.isFa) resources.getFont(R.font.vazirmatn_regular) else Typeface.DEFAULT
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(L10n.wrap(newBase))
    }

    /**
     * Another app's label in WayOut's standing language.
     * PackageManager label resources can stay cached in
     * the previous app locale across activity recreation:
     * Persian WhatsApp kept its Persian name after the
     * switch back to English (device report 2026-12-25).
     * Read the label resource through a package context
     * pinned to the standing locale instead, so every
     * language switch refreshes Connections and the
     * per-app picker. A label with no resource, or one
     * the package context cannot read, falls back to the
     * platform label and then the package name.
     */
    private fun localizedAppLabel(info: ApplicationInfo): String {
        val fallback = runCatching {
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(info.packageName)
        if (info.labelRes == 0) {
            return info.nonLocalizedLabel?.toString()
                ?.takeIf { it.isNotBlank() } ?: fallback
        }
        return runCatching {
            val locale = L10n.localeFor(L10n.language)
            val config = Configuration(resources.configuration)
            config.setLocale(locale)
            config.setLayoutDirection(locale)
            createPackageContext(info.packageName, 0)
                .createConfigurationContext(config)
                .resources.getString(info.labelRes)
        }.getOrDefault(fallback)
    }

    /**
     * Paragraph direction follows the app language, never the phone system locale (the locale text-direction constant reads the system default locale, which the app deliberately never mutates, so Persian app on an English phone got LTR paragraphs inside an RTL layout: settings labels hugged the chevron, 2026-12-25), on every
     * window root (main, sheets, center panels), never the
     * first strong character of the text. Without this a
     * Persian sentence opening with a Latin jargon word
     * (IP, VPN, WayOut) reads as an LTR paragraph: the line
     * breaks and alignment flip, the share-log body clipped
     * at its start on device (user report 2026-12-13), and
     * an English label like VPN in a Persian row sat at the
     * wrong side. Standard bidi: the paragraph is RTL, the
     * Latin run inside it stays LTR and right-aligned.
     * Children inherit, so one call per window root covers
     * every row, icon label and mixed sentence inside.
     */
    private fun appTextDirection(): Int =
        if (L10n.isFa) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR

    private fun appLayoutDirection(): Int =
        if (L10n.isFa) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR

    /**
     * Every window root pins layout direction beside text
     * direction, from the app language alone. Text
     * direction alone left the layout direction to the
     * dialog decor and the phone locale: start gravity,
     * view-start alignment, relative padding and row order
     * then resolved against a direction the app never
     * chose, and the WARP-only explanation and its
     * preferred-protocol label stood left aligned in
     * Persian while the protocol rows beside them stood
     * right (device screenshot 2026-12-29). One call per
     * window root, main, sheets and center panels, and
     * every child inherits the app direction.
     */
    private fun localeTextDirection(root: View) {
        root.layoutDirection = appLayoutDirection()
        root.textDirection = appTextDirection()
    }

    /**
     * The one text alignment road. Every label, paragraph,
     * heading, row title, subtitle, value, status line,
     * explanation, empty state, button and field is built
     * through one of these four, never a hand-rolled
     * gravity, text direction and alignment trio: the trio
     * was copied to some surfaces and missed on others,
     * and view-start alignment resolves against the
     * view's layout direction, which a GONE expansion
     * body measured before its window stood could carry
     * unresolved. Text-start alignment resolves against
     * the pinned paragraph direction instead: Persian
     * right, English, Chinese and Russian left, a Latin
     * label like MASQUE h2 at the same logical start as
     * the Persian beside it, whatever the ancestry, the
     * measure timing or the phone locale. Layout
     * direction is pinned on the view itself too, so
     * relative padding and compound drawables agree.
     * Centered surfaces stay centered through
     * centerAligned. Technical LTR islands, addresses,
     * manual rule syntax, the traffic counters, keep
     * physical left through ltrAligned, named at the
     * call site. A new text surface that skips this road
     * fails the audit test, not Arman's eyes.
     */
    private fun <T : TextView> T.startAligned(
        vertical: Int = Gravity.TOP,
    ): T = apply {
        layoutDirection = appLayoutDirection()
        textDirection = appTextDirection()
        textAlignment = View.TEXT_ALIGNMENT_TEXT_START
        gravity = Gravity.START or vertical
    }

    private fun <T : TextView> T.endAligned(
        vertical: Int = Gravity.TOP,
    ): T = apply {
        layoutDirection = appLayoutDirection()
        textDirection = appTextDirection()
        textAlignment = View.TEXT_ALIGNMENT_TEXT_END
        gravity = Gravity.END or vertical
    }

    private fun <T : TextView> T.centerAligned(
        vertical: Int = Gravity.CENTER_VERTICAL,
    ): T = apply {
        layoutDirection = appLayoutDirection()
        textDirection = appTextDirection()
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        gravity = Gravity.CENTER_HORIZONTAL or vertical
    }

    private fun <T : TextView> T.ltrAligned(
        vertical: Int = Gravity.TOP,
    ): T = apply {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        textDirection = View.TEXT_DIRECTION_LTR
        textAlignment = View.TEXT_ALIGNMENT_TEXT_START
        gravity = Gravity.LEFT or vertical
    }

    /**
     * Latin technical data at the logical start: a package
     * name, host or clock time reads left to right inside
     * itself and stands at the right in Persian, the left
     * elsewhere, beside the label it belongs to. Layout
     * direction is pinned on the view, so view-start
     * resolves against the app language alone.
     */
    private fun <T : TextView> T.startAlignedLtr(
        vertical: Int = Gravity.TOP,
    ): T = apply {
        layoutDirection = appLayoutDirection()
        textDirection = View.TEXT_DIRECTION_LTR
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        gravity = Gravity.START or vertical
    }

    /** Centered Latin technical data: an address, a share URI, a version chip. */
    private fun <T : TextView> T.centerAlignedLtr(): T = apply {
        layoutDirection = appLayoutDirection()
        textDirection = View.TEXT_DIRECTION_LTR
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        gravity = Gravity.CENTER
    }
    private var darkMode: Boolean = false
    private lateinit var heroKey: HeroKeyView
    private lateinit var statusRow: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var notifNote: LinearLayout
    // Dismissed for this connection only: re-armed while Off
    // and whenever the power intent generation moves, so a
    // tile disconnect and reconnect while this activity was
    // stopped (Off never observed here) still reminds once
    // on the next connect without nagging mid-session.
    private var notifNoteDismissed: Boolean = preservedNotifDismissed
    private var notifDismissedPowerGen: Int =
        preservedNotifDismissedPowerGen
    // Last ambient level the rings and hero key were driven
    // with: a battery saver toggle mid-session re-reads on
    // the refresh cadence instead of waiting for a phase
    // change that may never come while connected.
    private var lastAmbientLevel: AdaptivePolicy.Ambient? = null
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
    private var suppressHapticOnce: View? = null
    private var lastHeroTapMs: Long = 0L
    // Instant decor (user order): a press repaints the key at once,
    // the engine job runs behind it. The optimistic phase paints
    // until the real phase catches up or the window lapses, then the
    // real phase rules again. It never drives the engine.
    private var activityStarted: Boolean = false
    private var sharePoll: Runnable? = null
    private var speedSheetSync: (() -> Unit)? = null
    private var cleannessSheetSync: (() -> Unit)? = null
    private var gamingSheetSync: (() -> Unit)? = null
    private var lastStarred: Boolean? = null
    private var lastPinned: Boolean? = null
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
    private lateinit var pingChip: TextView
    private var pingMeasuring: Boolean = false
    private var pingNoReply: Boolean = false
    private lateinit var line3Row: LinearLayout
    private lateinit var percentView: TextView
    private lateinit var levelView: TextView
    private lateinit var gaugeBar: GradientBar
    // The connecting percent as displayed: it tweens to each phase
    // floor, then creeps toward the phase ceiling so the gauge never
    // sits still through a long entry hunt.
    private var connectShown: Float = preservedConnectShown
        set(value) {
            field = value
            preservedConnectShown = value
        }
    private var connectAnimator: ValueAnimator? = null
    private var connectTarget: Float = -1f
    private lateinit var nextExitButton: Button
    // The big traffic widget under the status card: current rates,
    // a live 60 second graph, and the session total as numbers.
    private lateinit var trafficCard: LinearLayout
    private lateinit var trafficDownView: TextView
    private lateinit var trafficUpView: TextView
    private lateinit var trafficTotalDownView: TextView
    private lateinit var trafficTotalUpView: TextView
    private lateinit var trafficGraph: TrafficGraphView
    private var trafficLastSeq: Long = -1L
    /** Session the traffic counters on screen belong to. */
    private var trafficSessionGen: Int = -1
    // The open Session steps sheet, while it is open: its list, its
    // scroll view, and the steps already rendered, so refresh() can
    // append new steps live and keep the list pinned to the newest.
    private var historySession: SheetSession? = null
    private var historyList: LinearLayout? = null
    private var historyEntryList: LinearLayout? = null
    private var historyEntryRendered:
        List<EntryEndpointHistoryPolicy.Record> = emptyList()
    private var historyScroll: ScrollView? = null
    private var historyRendered: List<NarrationStep> = emptyList()
    // Auto-scroll state for the open sheet (user order
    // 2026-12-19): pinned means the reader sits at or near the
    // newest entry and new entries keep it in view; scrolling
    // up into history unpins and nothing yanks the reader back
    // until they return near the bottom themselves. Tracked
    // from the reader's own scrolling, never recomputed after
    // an append, so a burst of entries landing at once cannot
    // unpin a reader who never moved. Touching holds the
    // position under the finger; autoScrolling marks our own
    // glide so its intermediate positions do not unpin.
    private var historyPinned: Boolean = true
    private var historyTouching: Boolean = false
    private var historyAutoScrolling: Boolean = false
    // The glide's target and last position, so its ending is
    // recognised even when it lands short of a bottom that
    // grew mid-glide or something else moves the list against
    // it: either ending clears historyAutoScrolling instead
    // of leaving the pin frozen on a reader now in history.
    // Superseded marks a jump that landed while the glide's
    // scroller still drains toward its old target.
    private var historyAutoScrollTargetY: Int = 0
    private var historyAutoScrollLastY: Int = 0
    private var historyAutoScrollSuperseded: Boolean = false
    // An entry landed while the finger held the list: the
    // release owes a catch up, judged by HistoryAutoScroll
    // .releaseAction. A release with nothing pending is a
    // nudge or a fling and is left exactly as the reader
    // made it.
    private var historyFollowPending: Boolean = false
    // One follow waiting for the layout pass that measures
    // the new rows, coalesced: a post() runs before that
    // pass and judged the distance against the old height,
    // landing one entry short. Instant and a release's
    // velocity ride along with the waiting follow.
    private var historyFollowAfterLayout: Boolean = false
    private var historyFollowInstant: Boolean = false
    private var historyReleaseVelocityY: Float? = null
    // Our own anchor correction when the history window
    // slides: its scroll change says nothing about the
    // reader and must not recompute the pin.
    private var historyAnchorAdjusting: Boolean = false
    private val historyTimeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private lateinit var countryValueView: TextView
    private lateinit var flagWashView: FlagWashView
    private lateinit var mainKeySection: FrameLayout
    private var mainRightColumn: LinearLayout? = null
    private var mainStackRoot: LinearLayout? = null
    private var mainEndPadPx: Int = 0
    private var mainTwoColumn: Boolean = false
    private val handler = Handler(Looper.getMainLooper())
    // Live overlays, so onDestroy can take every dialog window down
    // with the activity instead of leaking it across recreation, and
    // so a background result (an update check) knows a panel is up
    // and does not stack a sheet over it uninvited.
    private val liveSheets = HashSet<SheetSession>()
    private val livePanels = HashSet<CenterPanelSession>()
    // Running submenu height animators by body, so a rapid
    // re-tap cancels the stale one by name instead of letting
    // its end callback hide a reopened submenu.
    private val submenuAnimators = java.util.WeakHashMap<View, ValueAnimator>()
    private val submenuOpen = java.util.WeakHashMap<View, Boolean>()
    private val submenuWrappers = java.util.WeakHashMap<View, FrameLayout>()
    private var openOverlayCount = 0
    private var updateDialogOpen = false
    private var firstRunNoticeOpen = false
    private var announcementOpen = false
    /** Plain announcement waiting for the overlay over it to close. */
    private var pendingPlainAnnouncement: Announcement? = null
    // True once the launch post has restored preserved
    // overlays and offered the first-run notice: only then
    // may a blocking announcement take the screen, so it
    // never stacks over a restored panel or the first-run
    // notice, and the refresh beat cannot jump the queue.
    private var announcementLaunchReady = false
    private var settingsPanelOpen = false
    // The battery entry at the top of settings, while the panel
    // stands: onResume rechecks the exemption (ZedSecure's
    // ON_RESUME road) and hides it the moment the user set no
    // restriction in system settings. Cleared on dismiss.
    private var batteryEntry: View? = null
    private var gpsStandingRefresh: (() -> Unit)? = null
    // Bounded rechecks after returning from battery settings:
    // some OEM ROMs publish the exemption after onResume, and
    // one immediate read left the entry standing on a fixed
    // phone. Cancelled on stop and panel dismiss.
    private val batteryRechecks = ArrayList<Runnable>()
    private var sharePanelOpen = false
    private var aboutPanelOpen = false
    private var donationDialogOpen = false
    // The About donation card while About stands, so the
    // donation dialogue can freeze its glow while it covers
    // the card and resume it after, recreation included.
    private var aboutDonationCard: DonationCardView? = null
    private var countrySheetOpen = false
    private var historySheetOpen = false
    private var speedSheetOpen = false
    /** Restarts the connections tick after a stop, while its sheet stands. */
    private var connectionsTickRestart: (() -> Unit)? = null
    private var cleannessSheetOpen = false
    private var addSubscriptionOpen = false
    // Overlay preservation (user order 2026-12-16): every open
    // menu registers a capture lambda; on a configuration
    // recreation the captures run before the dialog windows go
    // down, and the new activity reopens the same stack with
    // the same staged values, scroll and expansion. A real
    // dismissal unregisters and clears, so closing a menu
    // still discards exactly what it always discarded.
    private val overlayCaptures = LinkedHashMap<OverlayKind, () -> Unit>()
    private var preservingOverlays = false

    private fun registerOverlay(kind: OverlayKind, capture: () -> Unit = {}) {
        if (kind !in preservedOverlayStack) preservedOverlayStack.add(kind)
        overlayCaptures[kind] = capture
    }

    private fun unregisterOverlay(kind: OverlayKind) {
        overlayCaptures.remove(kind)
        if (!preservingOverlays) {
            preservedOverlayStack.remove(kind)
            clearPreservedOverlay(kind)
            // Re-offer on overlay close: a waiting plain or
            // blocking announcement lands when the last
            // overlay leaves, instead of expiring behind a
            // long-lived panel or waiting a ticker beat.
            // Posted, so the closing dismissal finishes its
            // own bookkeeping first.
            if (preservedOverlayStack.isEmpty()) {
                handler.post {
                    if (!alive() || !activityStarted ||
                        preservedOverlayStack.isNotEmpty()
                    ) {
                        return@post
                    }
                    val pending = pendingPlainAnnouncement
                    if (pending != null && !announcementOpen) {
                        pendingPlainAnnouncement = null
                        offerAnnouncement(pending, attemptsLeft = 24)
                    } else {
                        offerBlockingAnnouncement()
                    }
                }
            }
        }
    }

    private fun restorePreservedOverlays() {
        if (!alive()) return
        for (kind in preservedOverlayStack.toList()) {
            when (kind) {
                OverlayKind.SHARE -> showShareProxyPanel()
                OverlayKind.ABOUT -> showAboutPanel()
                OverlayKind.DONATION -> showDonationDialog(
                    fromAnnouncement = donationFromAnnouncementOpen,
                )
                OverlayKind.FIRST_RUN -> maybeShowFirstRunNotice(forceRestore = true)
                OverlayKind.UPDATE -> preservedUpdateInfo?.let { showUpdateDialog(it) }
                OverlayKind.ANNOUNCEMENT -> {
                    // Rotation inside the closing motion: an
                    // entry already marked dismissed never
                    // resurrects. Support chosen before the
                    // recreation goes straight to the donation
                    // dialogue it was opening, power still
                    // blocked behind it; a plain dismissal
                    // simply stands resolved.
                    val entry = preservedAnnouncement
                    when {
                        entry == null -> Unit
                        preservedAnnouncementSupportChosen -> {
                            preservedAnnouncementSupportChosen = false
                            unregisterOverlay(OverlayKind.ANNOUNCEMENT)
                            showDonationDialog(fromAnnouncement = true)
                        }
                        entry.id in AnnouncementPrefs.dismissed(this) -> {
                            unregisterOverlay(OverlayKind.ANNOUNCEMENT)
                            refreshPendingBlockingAnnouncement()
                        }
                        else -> showAnnouncementDialog(entry)
                    }
                }
                OverlayKind.SETTINGS -> showSettingsPanel()
                OverlayKind.COUNTRY -> showCountryDialog()
                OverlayKind.ADD_SUBSCRIPTION -> showAddSubscriptionDialog { refresh() }
                OverlayKind.HISTORY -> showHistorySheet()
                OverlayKind.SPEED -> showSpeedTestSheet()
                OverlayKind.CLEANNESS -> showCleannessSheet()
                OverlayKind.ALWAYS_ON -> showAlwaysOnDialog()
            }
        }
    }

    /** False once this instance is leaving: late callbacks check it before touching views or dialogs. */
    private fun alive(): Boolean = !isFinishing && !isDestroyed

    /**
     * System bar and cutout insets as left, top, right,
     * bottom. API 29 safe. Gesture insets never ride
     * along: they name the system's touch areas, not
     * layout space, and folding the mandatory gesture
     * bottom into padding built an opaque dam across
     * the bottom of the screen that hid the country
     * card and footer (device report 2026-12-25). The
     * navigation bar is transparent, content scrolls
     * behind it, and the bar bottom alone is the space
     * the footer's resting place must clear.
     */
    @Suppress("DEPRECATION")
    private fun barInsets(insets: WindowInsets): IntArray =
        if (Build.VERSION.SDK_INT >= 30) {
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout(),
            )
            intArrayOf(bars.left, bars.top, bars.right, bars.bottom)
        } else {
            intArrayOf(
                insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom,
            )
        }

    /**
     * Keyboard bottom inset. Menus ignored it, so the keyboard
     * covered the bottom of every menu with a text field
     * (settings credentials and search, add subscription) on
     * every device, worst in landscape where the keyboard takes
     * half the short window. API 30 road; API 29 keeps the
     * platform pan.
     */
    private fun imeBottom(insets: WindowInsets): Int =
        if (Build.VERSION.SDK_INT >= 30) {
            insets.getInsets(WindowInsets.Type.ime()).bottom
        } else {
            0
        }

    /** Last system bar + cutout insets the main window saw, for menu windows opening over it. */
    private var lastBarInsetsPx = intArrayOf(0, 0, 0, 0)

    /**
     * Landscape menus stretch to the top (user order 2026-12-16):
     * the same little space above the menu as below it, instead of
     * the wasted real estate a centered panel or a 55 percent
     * sheet leaves over a short landscape window. Portrait keeps
     * the founded opening shapes.
     */
    private val menuStretchLandscape: Boolean
        get() = windowWidthPx() > windowHeightPx()

    /**
     * The landscape left band, root cause: no window declared a
     * display cutout mode, so the platform default letterboxed
     * every window clear of the camera cutout in landscape and
     * the band beside it stayed undimmed window background.
     * Official road (developer.android.com display cutout guide):
     * shortEdges in the theme for the activity, always for the
     * full-window menu dialogs (floating windows must not use
     * shortEdges), shortEdges again on API 29 where always does
     * not exist yet. Content stays clear of the cutout through
     * the barInsets padding and margins every surface already
     * applies; only the background and scrim now fill the band.
     */
    private fun applyCutoutMode(window: android.view.Window) {
        val attrs = window.attributes
        attrs.layoutInDisplayCutoutMode =
            if (Build.VERSION.SDK_INT >= 30) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        window.attributes = attrs
    }

    /**
     * Every full-window menu dialog is edge to edge, the
     * same road the activity window takes. A Dialog is
     * not edge to edge by default: without this its decor
     * insets the content root between the system bars,
     * while every sheet and panel height, margin and
     * inset calculation in this file assumes the root is
     * the whole window. The scrim then stops short of
     * the header and footer strips, which stay bright
     * over a docked sheet, and the sheet top and title
     * clip against the inset root instead of docking
     * under the status bar (device video 2026-12-28,
     * latest24: Session steps title clipped at the top,
     * WayOut header and Made with love footer bleeding
     * through a fullscreen sheet). The insets listeners
     * on each root already move the bars inside as
     * padding, margins and end padding, so nothing is
     * counted twice once the root is the window. The
     * navigation contrast scrim goes off with it, the
     * activity road, or the platform paints its own
     * band over the sheet bottom.
     */
    private fun applyDialogEdgeToEdge(window: android.view.Window) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    /** Assign text only on change: refresh runs on a cadence and unchanged text must not relayout. */
    private fun setTextIfChanged(view: TextView, text: String) {
        val shown = L10n.t(text)
        if (view.text?.toString() != shown) view.text = shown
    }

    /**
     * Dynamic raw text (country and config names, IPs,
     * counters, already localized strings) never rides the
     * translation table: a raw value that happens to match
     * a table key, or carry a pattern the table rewrites,
     * must stand exactly as the data gave it.
     */
    private fun setRawTextIfChanged(view: TextView, text: String) {
        if (view.text?.toString() != text) view.text = text
    }

    /**
     * Iran never rides the regional-indicator emoji: that glyph
     * is the Islamic Republic flag. Every app-generated Iran
     * label carries the bundled high-detail lion-and-sun vector
     * as an inline image instead, sized from the standing text
     * so status, menus and sheets keep one flag shape at every
     * font scale. Other countries keep their emoji flag.
     */
    private fun lionSunSpan(textSizePx: Float): ImageSpan {
        val drawable = getDrawable(R.drawable.ic_flag_lion_sun)!!.mutate()
        val height = (textSizePx * 0.86f).roundToInt().coerceAtLeast(1)
        val width = (height * 1050f / 600f).roundToInt().coerceAtLeast(1)
        drawable.setBounds(0, 0, width, height)
        return ImageSpan(drawable, ImageSpan.ALIGN_CENTER)
    }

    private fun countryFlagLabel(
        textSizePx: Float,
        code: String?,
        label: String,
        separator: String = " ",
    ): CharSequence {
        val normalized = code?.trim()?.uppercase(Locale.ROOT)
            ?.let { if (it == "UK") "GB" else it }
        if (normalized != "IR") {
            val flag = normalized?.let { Countries.flagOf(it) }.orEmpty()
            return if (flag.isEmpty()) label else "$flag$separator$label"
        }
        return SpannableStringBuilder().apply {
            append('\uFFFC')
            setSpan(
                lionSunSpan(textSizePx), 0, 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            append(separator).append(label)
        }
    }

    private fun countryFlagLabel(
        view: TextView,
        code: String?,
        label: String,
        separator: String = " ",
    ): CharSequence = countryFlagLabel(view.textSize, code, label, separator)

    private fun setCountryFlagText(view: TextView, code: String?, label: String) {
        val text = countryFlagLabel(view, code, label)
        if (view.text?.toString() != text.toString()) view.text = text
    }

    private fun iranFlagSpanned(view: TextView, text: String): CharSequence =
        iranFlagSpanned(view.textSize, text)

    /** Bidi-isolate a spanned label without flattening its flag span. */
    private fun isolateFlagLabel(value: CharSequence): CharSequence =
        if (!L10n.isFa) {
            value
        } else {
            SpannableStringBuilder().apply {
                append(BidiPolicy.FSI)
                append(value)
                append(BidiPolicy.PDI)
            }
        }

    /**
     * A config or subscription name is external text and can
     * carry the Iran emoji itself. Display copies swap that one
     * glyph for the same lion-and-sun vector; the stored name,
     * identity matching and logs never change.
     */
    private fun iranFlagSpanned(textSizePx: Float, text: String): CharSequence {
        val iranEmoji = "\uD83C\uDDEE\uD83C\uDDF7"
        if (!text.contains(iranEmoji)) return text
        val out = SpannableStringBuilder()
        var start = 0
        while (true) {
            val hit = text.indexOf(iranEmoji, start)
            if (hit < 0) {
                out.append(text.substring(start))
                return out
            }
            out.append(text.substring(start, hit))
            val spanStart = out.length
            out.append('\uFFFC')
            out.setSpan(
                lionSunSpan(textSizePx), spanStart, spanStart + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            start = hit + iranEmoji.length
        }
    }

    private fun setVisibilityIfChanged(view: View, visibility: Int) {
        if (view.visibility != visibility) view.visibility = visibility
    }

    /** One row of the split tunneling app list: an installed app the user can pick, loaded off the UI thread. */
    private data class AppEntry(
        val packageName: String,
        val label: String,
        val icon: Drawable?,
        val system: Boolean,
    )

    // The latency shown on line 2; it tweens to each new heartbeat
    // measurement instead of snapping.
    private var pingAnimator: ValueAnimator? = null

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            // Cadence by what can actually change, measured
            // in refreshes per minute: transitional phases,
            // overlays and painted presses keep 700 ms (86/min).
            // Connected and static aligns to the stats
            // thread's one-second sample (60/min): speeds,
            // totals and the graph move once a second, so a
            // faster ticker only re-reads the same fields.
            // Off or failed and static (no overlay, no
            // optimistic paint) watches only for an outside
            // start (tile, notification) at 2500 ms (24/min);
            // a failure reason is static until the user acts.
            val static = optimisticPhase == null && openOverlayCount == 0
            val delayMs = when {
                static && (Engine.phase == Engine.Phase.OFF ||
                    Engine.phase == Engine.Phase.FAILED) -> 2500L
                static && Engine.phase == Engine.Phase.CONNECTED -> 1000L
                else -> 700L
            }
            handler.postDelayed(this, delayMs)
        }
    }

    // Every layout length is relative: token dp values are fractions
    // of a 411dp reference width, scaled by the actual screen width.
    // Hairlines stay 1dp and touch targets keep the 48dp floor.
    private var dpCacheKey: String = ""
    private var dpCacheScale: Float = 1f
    private var dpCacheDensity: Float = 1f
    private fun dp(value: Int): Int {
        val metrics = resources.displayMetrics
        if (value <= 1) {
            return if (value <= 0) 0 else
                (value * metrics.density).roundToInt().coerceAtLeast(1)
        }
        // Window width, not full display width: in split screen the
        // app gets half the display and every length must scale to
        // the half it actually has.
        val cacheKey = "${resources.configuration.screenWidthDp}/${metrics.density}"
        if (cacheKey != dpCacheKey) {
            dpCacheKey = cacheKey
            dpCacheDensity = metrics.density
            val widthDp = resources.configuration.screenWidthDp.toFloat()
                .takeIf { it > 0f } ?: (metrics.widthPixels / metrics.density)
            dpCacheScale = (widthDp / 411f).coerceIn(0.85f, 1.15f)
        }
        val scale = dpCacheScale
        val scaled = (value * metrics.density * scale).roundToInt()
        return if (value >= DesignTokens.Component.MinTouchDp) {
            maxOf(
                scaled,
                (DesignTokens.Component.MinTouchDp * metrics.density).roundToInt(),
            )
        } else scaled
    }

    // Responsive main layout, rebuilt 2026-12-16 from the official
    // Android adaptive guidance after another phone showed a large
    // unused top and the country card clipped at the bottom:
    // https://developer.android.com/develop/ui/views/layout/responsive-adaptive-design-with-views
    // https://developer.android.com/develop/adaptive-apps/guides/use-window-size-classes
    // https://developer.android.com/develop/ui/views/layout/insets
    //
    // The old stack budgeted 99 percent of the FULL window bounds,
    // which include the system bars, then added bar insets again.
    // On a phone whose decor already inset the content, the stack
    // was taller than the root it lived in. The founded shape now:
    // edge to edge on every API level, insets applied once as root
    // padding, sections sized by wrap_content, match_parent and
    // LinearLayout weights inside the safe area, and logical
    // minimum heights that shrink in budget order. Extra height is
    // distributed by weight; portrait fit tiers keep every element on one
    // screen, landscape stands natural and scrolls. Portrait is
    // always the default one column, tablet included (user order
    // 2026-12-20): width alone never promotes a portrait window
    // into the landscape shape. A landscape window at medium
    // width and up (the official 600dp breakpoint, landscape
    // phones and tablets) is two columns: power on the left,
    // status, traffic and country in a fitted right column.
    // The width floor stays so a narrow landscape split or
    // freeform window keeps the readable single column instead
    // of squeezing two. Window bounds only choose the shape;
    // they never size a section directly.
    // API 29 has no currentWindowMetrics, and displayMetrics
    // is the whole display: in split screen every fraction
    // sized off it overflowed the half window the app
    // actually holds. The decor is the window itself once
    // laid out; before layout the configuration's screen
    // size is the window size. Both clamp to the display,
    // so a stale decor from a larger shape never wins.
    private fun windowHeightPx(): Int =
        if (Build.VERSION.SDK_INT >= 30) {
            windowManager.currentWindowMetrics.bounds.height()
        } else {
            val display = resources.displayMetrics.heightPixels
            val decor = runCatching { window.decorView.height }
                .getOrDefault(0)
            val config = (resources.configuration.screenHeightDp *
                resources.displayMetrics.density).roundToInt()
            when {
                decor > 0 -> minOf(decor, display)
                config > 0 -> minOf(config, display)
                else -> display
            }
        }

    private fun windowWidthPx(): Int =
        if (Build.VERSION.SDK_INT >= 30) {
            windowManager.currentWindowMetrics.bounds.width()
        } else {
            val display = resources.displayMetrics.widthPixels
            val decor = runCatching { window.decorView.width }
                .getOrDefault(0)
            val config = (resources.configuration.screenWidthDp *
                resources.displayMetrics.density).roundToInt()
            when {
                decor > 0 -> minOf(decor, display)
                config > 0 -> minOf(config, display)
                else -> display
            }
        }

    private fun pctH(fraction: Float): Int =
        (windowHeightPx() * fraction).roundToInt()

    private fun pctW(fraction: Float): Int =
        // Cap the basis: pctW padding on a tablet window
        // overflowed chip rows; lengths stop growing past
        // a large-phone width, weights take the rest.
        (minOf(windowWidthPx(), layoutDp(600)) * fraction).roundToInt()

    /** A true density-independent length for the main layout. */
    private fun layoutDp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    private val windowWidthDp: Float
        get() = windowWidthPx() / resources.displayMetrics.density

    private val windowHeightDp: Float
        get() = windowHeightPx() / resources.displayMetrics.density

    /**
     * The landscape shape, by window orientation first (user
     * order 2026-12-20): a portrait window is always the
     * default one column, however wide the tablet, and only a
     * landscape window (wider than tall, the same test the
     * menus use) at the official 600dp medium-width breakpoint
     * and up, landscape phones and tablets, takes two columns.
     * Square counts as portrait, matching the menu test.
     * Rotation recreates the activity, so the shape is chosen
     * fresh in onCreate and preserved state rides over as
     * before.
     */
    private val mainLayoutTwoColumn: Boolean
        get() = windowWidthPx() > windowHeightPx() && windowWidthDp >= 600f

    /**
     * Landscape window, wider than tall, the same test the
     * menus use; square counts as portrait. Landscape
     * stands at natural heights and scrolls (user order
     * 2026-12-25): the fit-to-one-screen order was about
     * portrait, and shrinking every card into a landscape
     * phone's little vertical space crushed the screen.
     */
    private val mainLandscape: Boolean
        get() = windowWidthPx() > windowHeightPx()

    /** Official compact-height breakpoint: most landscape phones. */
    private val mainLayoutCompactHeight: Boolean
        get() = windowHeightDp < 480f

    // Type follows the window size class, never a fraction of the
    // full height, and never cancels the user's font scale: text
    // sizes are sp, large fonts grow the wrap_content rows, and
    // fit tiers absorb what no longer fits.
    private val mainScale: Float
        get() = when {
            mainLayoutTwoColumn -> 1f
            windowWidthDp < 360f || windowHeightDp < 640f -> 0.92f
            windowHeightDp >= 900f -> 1.05f
            else -> 1f
        }

    /** Main-screen text size for the current window size class. */
    private fun ts(base: Float): Float = base *
        AdaptivePolicy.typeFactor(mainScale, resources.configuration.fontScale)

    /**
     * Main touch target by fit tier: 48dp wherever height
     * allows, proportionally smaller only in compact tiers
     * after traffic, hero, gaps and padding gave their spare
     * (AdaptivePolicy.fit), 36dp floor in the micro tier.
     * Sheets and panels keep the full 48dp target.
     */
    private fun mainBox(): Int = layoutDp(mainFit.touchDp)

    /**
     * Text fit (user order 2026-12-25, slogan clipped with
     * an ellipsis on his phone): every fixed label in a
     * constrained row autosizes toward the AdaptivePolicy
     * floor before ellipsis may stand, in every language
     * and at every font scale. The founded road is the
     * platform autosizing TextView (API 26+, app floor 29):
     * it refits on text and width changes by itself, so
     * dynamic labels (status, country, counts) stay fitted
     * without a watcher. Sizes ride in px from the sp base
     * through scaledDensity, so the floor keeps the user's
     * font scale proportion instead of cancelling it.
     * Callers must give the view a constrained width
     * (weight, match_parent or a max width): autosize in a
     * wrap_content width grows the view instead of
     * shrinking the text. Ellipsis remains only below the
     * floor, and for dynamic data where truncation is the
     * honest shape (package, host, config name).
     */
    private fun TextView.fitText(baseSp: Float, lines: Int = 1) {
        maxLines = lines
        if (ellipsize == null) ellipsize = TextUtils.TruncateAt.END
        val scaled = resources.displayMetrics.scaledDensity
        val minPx = (AdaptivePolicy.autoSizeMinSp(baseSp) * scaled).roundToInt()
        val maxPx = (baseSp * scaled).roundToInt()
        if (maxPx > minPx) {
            setAutoSizeTextTypeUniformWithConfiguration(
                minPx, maxPx, maxOf(1, (0.5f * scaled).roundToInt()),
                TypedValue.COMPLEX_UNIT_PX,
            )
        }
    }

    // Device adaptation (AdaptivePolicy): density-tiered neon,
    // ambient motion by battery saver, low RAM, density and
    // refresh rate, large font scale never cancelled. Read
    // live, so toggling battery saver lands on the next ring
    // update without a restart.
    private val densityDpi: Int
        get() = resources.displayMetrics.densityDpi

    private fun ambientLevel(): AdaptivePolicy.Ambient {
        val powerSave = getSystemService(PowerManager::class.java)
            ?.isPowerSaveMode == true
        val lowRam = getSystemService(ActivityManager::class.java)
            ?.isLowRamDevice == true
        @Suppress("DEPRECATION")
        val refreshHz = windowManager.defaultDisplay?.refreshRate ?: 60f
        return AdaptivePolicy.ambient(powerSave, lowRam, densityDpi, refreshHz)
    }

    /** Neon shadow for a TextView, density tiered. */
    private fun TextView.neonShadow(baseDp: Int, color: Int, darkAlpha: Int, lightAlpha: Int) {
        setShadowLayer(
            dp(AdaptivePolicy.shadowRadiusDp(baseDp, densityDpi)).toFloat(), 0f, 0f,
            Color.argb(
                AdaptivePolicy.shadowAlpha(
                    if (darkMode) darkAlpha else lightAlpha, densityDpi,
                ),
                Color.red(color), Color.green(color), Color.blue(color),
            ),
        )
    }

    /** One vertical rhythm, by height class: 8, 12 or 16dp. */
    private fun mainGap(): Int = layoutDp(mainFit.gapDp)

    /**
     * Height the fit budget cannot spend, in dp: the system
     * bar and cutout insets the root padding adds, plus the
     * notification banner while it can stand (permission
     * denied and not dismissed: its close target plus
     * padding and one gap). Reserving only while the banner
     * can stand keeps the granted phone on its exact tier;
     * a dismissal or grant mid-session keeps the tier until
     * recreation, so the stack never jumps under the user.
     */
    private fun mainReservedDp(): Float {
        val density = resources.displayMetrics.density
        val insetsPx = if (Build.VERSION.SDK_INT >= 30) {
            val windowInsets = windowManager.currentWindowMetrics.windowInsets
            val bars = windowInsets.getInsets(
                WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout(),
            )
            // Pre-attach currentWindowMetrics can report
            // zero insets; zero is not a measurement, fall
            // through to the dimen road below instead of
            // budgeting as if the bars cost nothing and
            // leaving the footer under the pill at rest.
            (bars.top + bars.bottom).takeIf { it > 0 }
                ?: run {
                    fun dimen(name: String): Int {
                        val id = resources.getIdentifier(name, "dimen", "android")
                        return if (id > 0) resources.getDimensionPixelSize(id) else 0
                    }
                    dimen("status_bar_height") + dimen("navigation_bar_height")
                }
        } else if (lastBarInsetsPx[1] + lastBarInsetsPx[3] > 0) {
            lastBarInsetsPx[1] + lastBarInsetsPx[3]
        } else {
            fun dimen(name: String): Int {
                val id = resources.getIdentifier(name, "dimen", "android")
                return if (id > 0) {
                    resources.getDimensionPixelSize(id)
                } else {
                    0
                }
            }
            dimen("status_bar_height") + dimen("navigation_bar_height")
        }
        return insetsPx / density
    }

    /** Main fit tier for this window, chosen once at build. */
    private val mainFit: AdaptivePolicy.Fit by lazy {
        AdaptivePolicy.fit(
            windowHeightDp,
            resources.configuration.fontScale,
            mainLayoutTwoColumn,
            reservedDp = mainReservedDp(),
            bannerVisible = !notificationsGranted() &&
                !notifNoteDismissed,
            landscapeScroll = mainLandscape,
            persian = L10n.isFa,
        )
    }

    /** The hero key's laid-out size in px, set from its measured section. */
    private var keySizePx: Int = 0

    // ---------------------------------------------------------- main screen build
    // Programmatic Views, no layout XML: onCreate resolves the
    // palette, builds header, key, status card, traffic card and
    // country card for portrait or the two-column wide shape,
    // then restores preserved overlays over the fresh screen.
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LivingLog.init(this)
        Engine.loadSelection(this)
        // GPS journal recovery on app open: a kill or crash
        // while spoofing must not leave a spoofed location
        // standing for a user who never reconnects. Only
        // with no session standing; a live session owns its
        // applied state and reconciles it itself.
        if (Engine.phase == Engine.Phase.OFF) {
            Thread({
                runCatching { GpsSpoof.reconcileNoSession(applicationContext) }
            }, "wayout-gps-recover").apply { isDaemon = true }.start()
        }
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
        palette = DesignTokens.themedPalette(
            themeMode, Engine.pureBlack(this), systemDark,
            DesignTokens.accentById(Engine.appAccentId(this)), this,
        )
        val space = DesignTokens.Space

        // One uniform background for the whole app: the window
        // background itself is the surface (the theme names it too,
        // for the frames before this runs), so the system bar area,
        // which shows the window background on current Android, can
        // never read as a darker strip above the wordmark.
        window.setBackgroundDrawable(ColorDrawable(palette.surface))
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = palette.surface
        // Transparent navigation with no contrast scrim:
        // content scrolls behind the pill, never under an
        // opaque band (user order 2026-12-25, remove the
        // bottom dam completely).
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }
        applySystemBarAppearance(window)

        // Edge to edge on every supported API level, so the root
        // always receives the full window and the insets below are
        // the one and only system-bar allowance. Without this, older
        // phones inset the decor first and the old percentage stack
        // counted the bars twice.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyCutoutMode(window)
        mainTwoColumn = mainLayoutTwoColumn
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // The ambient glow overflows its section on purpose.
            clipChildren = false
            clipToPadding = false
        }
        mainStackRoot = root
        mainEndPadPx = layoutDp(mainFit.rootPadDp + 4)
        // Portrait fits one screen: fit tiers step every
        // section minimum down and weights absorb the rest
        // (user order 2026-12-25). Landscape stands natural
        // and scrolls, the initial road: two columns scroll
        // the right column only, a narrow landscape window
        // scrolls the whole stack. The single-column stack
        // always rides a fill-viewport scroller, so scroll
        // hops in exactly when the content's minimum height
        // exceeds the window, in any orientation, split
        // shape or font scale, instead of a tier condition
        // guessing wrong and clipping the footer; when the
        // portrait fit stands, the scroller fills the
        // viewport exactly and nothing can scroll. Below
        // the sub-micro tier the root also keeps the tier's
        // budget height as its minimum.
        val mainOuter: View = if (mainTwoColumn) {
            root
        } else {
            ScrollView(this).apply {
                isFillViewport = true
                overScrollMode = View.OVER_SCROLL_NEVER
                clipChildren = false
                // Never clip to padding: clipping at the
                // bottom inset drew the opaque dam across
                // the screen that hid the country card
                // (device report 2026-12-25). The bottom
                // inset rides inside the scrolled content
                // as its end padding instead, so cards
                // scroll behind the transparent navigation
                // bar and the footer rests above it at
                // maximum scroll, reachable in both
                // orientations.
                clipToPadding = false
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                addView(
                    root,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
                // The stack minimum is its fit budget
                // plus the end padding inside it, in
                // every tier, not only sub-micro: when
                // the budget exceeds the window the
                // stack stands taller than the viewport
                // and the scroller has real range, so
                // swipe up on any card scrolls and the
                // footer is reachable; when the budget
                // fits, fill-viewport stretches the
                // stack to the window exactly and the
                // weighted sections share the spare.
                // The inset listener raises this by the
                // navigation inset with the end padding.
                root.minimumHeight = layoutDp(
                    mainFit.contentBudgetDp(
                        mainTwoColumn,
                        !notificationsGranted() && !notifNoteDismissed,
                    ),
                ) + layoutDp(mainFit.rootPadDp + 4)
            }
        }
        mainOuter.background = ambientBackground()
        // Side margins by width class, with a readable content cap:
        // 600dp in one column, 1040dp across two. Insets add once,
        // on top of a small fixed clearance, never a percentage of
        // the window.
        val sideMargin = layoutDp(if (mainTwoColumn) 24 else 16)
        val maxContent = layoutDp(if (mainTwoColumn) 1040 else DesignTokens.Component.MaxPanelWidthDp)
        val sidePad = maxOf(sideMargin, (windowWidthPx() - maxContent) / 2)
        mainOuter.setPadding(sidePad, layoutDp(mainFit.rootPadDp), sidePad, 0)
        if (!mainTwoColumn) {
            root.setPadding(0, 0, 0, layoutDp(mainFit.rootPadDp + 4))
        }
        mainOuter.setOnApplyWindowInsetsListener { view, insets ->
            val bars = barInsets(insets)
            lastBarInsetsPx = bars
            // Equal side padding, larger inset both sides:
            // asymmetric padding shifts the capped content
            // column toward the smaller inset in landscape,
            // the same stuck-right root the menus had. No
            // bottom padding on the outer view: a padded
            // scroller clips or dams the stack at the
            // navigation inset. The bottom inset is end
            // padding inside the scrolled content (the
            // stack in one column, the right column across
            // two), so content draws behind the
            // transparent navigation bar while scrolling
            // and the footer rests clear of it at the end.
            val sideInset = maxOf(bars[0], bars[2])
            view.setPadding(
                sidePad + sideInset, bars[1] + layoutDp(mainFit.rootPadDp),
                sidePad + sideInset, 0,
            )
            val endPad = bars[3] + layoutDp(mainFit.rootPadDp + 4)
            mainEndPadPx = endPad
            if (mainTwoColumn) {
                mainRightColumn?.setPadding(0, 0, 0, endPad)
            } else {
                root.setPadding(0, 0, 0, endPad)
            }
            applyMainMinimums(apparentPhase() == Engine.Phase.OFF)
            insets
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
        // Wordmark and slogan fit the header width left
        // beside the three buttons: match_parent inside the
        // weighted title column plus autosize, so the slogan
        // shrinks a step instead of clipping with an
        // ellipsis (user report 2026-12-25), Russian long
        // form and large font scale included. Tracking
        // stays; the size gives, not the words.
        titleColumn.addView(
            TextView(this).startAligned().apply {
                text = "WayOut"
                textSize = ts(DesignTokens.Type.Wordmark)
                typeface = wordmarkFont
                letterSpacing = DesignTokens.Type.WordmarkSpacing
                setTextColor(palette.onSurface)
                setLineSpacing(0f, 1.15f)
                fitText(ts(DesignTokens.Type.Wordmark))
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        titleColumn.addView(
            TextView(this).startAligned().apply {
                text = L10n.t("SEAMLESS CONNECTION")
                textSize = ts(DesignTokens.Type.Label)
                letterSpacing = if (L10n.language == L10n.ENGLISH) 0.18f else 0f
                setTextColor(palette.onSurfaceVariant)
                setPadding(0, layoutDp(2), 0, 0)
                fitText(ts(DesignTokens.Type.Label))
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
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
            contentDescription = L10n.t("Share proxy")
            setPadding(mainBox() / 4, mainBox() / 4, mainBox() / 4, mainBox() / 4)
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
                rounded(palette.surfaceContainer, DesignTokens.Radius.Chip + 4, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Chip + 4),
            )
            setHapticClickListener { showShareProxyPanel() }
        }
        addPressScale(shareProxyButton)
        headerRow.addView(
            shareProxyButton,
            LinearLayout.LayoutParams(mainBox(), mainBox())
                .apply { marginEnd = layoutDp(8) },
        )
        // About button, another rounded square at the left side of
        // the settings button (user order 2026-12-12), same sizing
        // language as the gear.
        val aboutButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_info)
            setColorFilter(palette.onSurface)
            contentDescription = L10n.t("About")
            setPadding(mainBox() / 4, mainBox() / 4, mainBox() / 4, mainBox() / 4)
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
                rounded(palette.surfaceContainer, DesignTokens.Radius.Chip + 4, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Chip + 4),
            )
            setHapticClickListener { showAboutPanel() }
        }
        addPressScale(aboutButton)
        headerRow.addView(
            aboutButton,
            LinearLayout.LayoutParams(mainBox(), mainBox())
                .apply { marginEnd = layoutDp(8) },
        )
        val settingsButton = ImageView(this).apply {
            setImageResource(R.drawable.ic_settings)
            setColorFilter(palette.onSurface)
            contentDescription = L10n.t("Settings")
            // A height-fraction touch box around the gear.
            setPadding(mainBox() / 4, mainBox() / 4, mainBox() / 4, mainBox() / 4)
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
                rounded(palette.surfaceContainer, DesignTokens.Radius.Chip + 4, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Chip + 4),
            )
            setHapticClickListener { showSettingsPanel() }
        }
        addPressScale(settingsButton)
        headerRow.addView(
            settingsButton,
            LinearLayout.LayoutParams(mainBox(), mainBox()),
        )
        headerRow.minimumHeight = layoutDp(mainFit.headerDp)
        root.addView(
            headerRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // The hero key section: two stacked glow washes (cross-faded on
        // state changes) behind a column holding the circular key and
        // its label. The glow views are laid out at the key's size and
        // scaled up, so the wash can spill past the section without
        // inflating its height.
        val keySection = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            minimumHeight = layoutDp(mainFit.keyDp)
        }
        mainKeySection = keySection
        val mainGap = mainGap()
        // The key takes the measured section it is given, capped at
        // its design size in one column and a step larger across
        // two. It is resized from the section's real bounds below,
        // never from a fraction of the full window.
        val keySize = layoutDp(mainFit.keyDp)
        keySizePx = keySize
        glowBack = View(this)
        glowFront = View(this)
        for (glow in listOf(glowBack, glowFront)) {
            glow.scaleX = DesignTokens.Component.GlowSizeDp.toFloat() /
                (DesignTokens.Component.KeyDiameterDp + 2 * DesignTokens.Component.KeyHaloDp) *
                AdaptivePolicy.glowScale(densityDpi)
            glow.scaleY = glow.scaleX
            // Center the wash on the disc, above the section's middle.
            glow.translationY = -layoutDp(12).toFloat()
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
            ringColor = palette.primary
            visibility = View.GONE
        }
        burstRing = PulseRingView(this).apply {
            ringColor = palette.primary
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
                    gravity = Gravity.CENTER
                },
            )
        }
        val keyColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        heroKey = HeroKeyView(this).apply {
            contentDescription = L10n.t("Connect")
            // Windscribe copy: hapticClickable plays ContextClick, then
            // runs the click. Named adaptations, user orders
            // 2026-12-12 and 2026-12-16: the power key plays one
            // platform step stronger than a plain click, CONFIRM on
            // API 30+, LONG_PRESS below, because VIRTUAL_KEY read as
            // only a faint tick on device.
            setHapticClickListener {
                lastHeroTapMs = android.os.SystemClock.elapsedRealtime()
                toggle()
            }
        }
        keyColumn.addView(
            heroKey,
            LinearLayout.LayoutParams(keySize, keySize).apply { gravity = Gravity.CENTER_HORIZONTAL },
        )
        // Resize the key, glow and rings from the section's measured
        // bounds. The section is weighted inside the safe area, so
        // this is the space the key truly has in every window class,
        // split screen and fold included.
        keySection.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val sectionWidth = right - left
            val sectionHeight = bottom - top
            if (sectionWidth > 0 && sectionHeight > 0) {
                val cap = layoutDp(if (mainTwoColumn) 240 else 208)
                // Proper size from the section, floored at
                // the tier key, but never past the section
                // itself: a short landscape split gives the
                // key column less than the natural key, and
                // the disc must shrink to its space instead
                // of spilling over header and cards.
                val size = minOf(sectionWidth, sectionHeight, cap)
                    .coerceAtLeast(
                        minOf(
                            layoutDp(mainFit.keyDp),
                            sectionWidth,
                            sectionHeight,
                        ),
                    )
                if (size != keySizePx) {
                    keySizePx = size
                    for (view in listOf(glowBack, glowFront, pulseRing, burstRing, heroKey)) {
                        val params = view.layoutParams
                        params.width = size
                        params.height = size
                        view.layoutParams = params
                    }
                    glowBack.translationY = -size * 0.06f
                    glowFront.translationY = -size * 0.06f
                    // The gradient radius is baked in px at
                    // creation: a tap that reweights the stack
                    // resizes the key, and the standing glow
                    // must re-bake at the new size instead of
                    // keeping the old tap's radius.
                    val shownGlow = if (glowOnFront) glowFront else glowBack
                    shownGlow.background = glowDrawable(glowColorShown)
                }
            }
        }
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
        // entry events. One line in the row; a long caption
        // autosizes toward the floor before it may
        // ellipsize, and never pushes the button off.
        statusView = TextView(this).centerAligned().apply {
            textSize = ts(DesignTokens.Type.Detail)
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.2f)
            fitText(ts(DesignTokens.Type.Detail))
            minHeight = mainBox()
            // The status line is a pill: a tinted rounded surface with
            // comfortable padding, one calm object. It is also the tap
            // target for the session steps sheet, and the ripple plus
            // press scale make that visible.
            setPadding(layoutDp(16), layoutDp(6), layoutDp(16), layoutDp(6))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
                rounded(palette.surfaceContainer, DesignTokens.Radius.Full, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Full),
            )
            contentDescription = L10n.t("Status. Tap for this session's steps.")
            setHapticClickListener { showHistorySheet() }
        }
        addPressScale(statusView)
        statusRow.addView(
            statusView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f),
        )
        // Next exit: an M3 tonal button, secondaryContainer fill,
        // onSecondaryContainer text, full-round shape, sized to the
        // status pill so the row is one height throughout.
        nextExitButton = Button(this).centerAligned().apply {
            text = L10n.t("Next exit")
            textSize = ts(DesignTokens.Type.Detail)
            // Capped share of the row plus autosize: a long
            // translation or large font shrinks the label
            // instead of starving the status pill.
            maxWidth = (windowWidthPx() * 0.42f).roundToInt()
            fitText(ts(DesignTokens.Type.Detail))
            typeface = rajdhaniBold
            isAllCaps = false
            setTextColor(palette.onSecondaryContainer)
            minHeight = mainBox()
            minWidth = 0
            setPadding(layoutDp(16), 0, layoutDp(16), 0)
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSecondaryContainer)),
                rounded(palette.secondaryContainer, DesignTokens.Radius.Full, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Full),
            )
            contentDescription = L10n.t("Next exit. Switch to another checked exit.")
            setHapticClickListener {
                if (Engine.blockingHold &&
                    !announcementPowerBlocked()
                ) {
                    // The pill is Retry while traffic is held;
                    // the hero key disconnects. Both roads stay
                    // on the main screen, nobody is trapped.
                    optimisticFrom = Engine.Phase.FAILED
                    optimisticPhase = Engine.Phase.ENTRY
                    optimisticAtMs = android.os.SystemClock.elapsedRealtime()
                    optimisticPowerGen = Engine.claimPowerIntent(true)
                    optimisticEngineGen = Engine.sessionGeneration()
                    stopConnectGauge()
                    refresh()
                    startForegroundService(
                        Intent(this@MainActivity, WayOutVpnService::class.java)
                            .setAction(WayOutVpnService.ACTION_RETRY)
                            .putExtra(
                                WayOutVpnService.EXTRA_POWER_GENERATION,
                                optimisticPowerGen,
                            ),
                    )
                } else {
                    Engine.nextExit()
                }
            }
            // The skip-next line icon, tinted to the label color.
            val nextIcon = getDrawable(R.drawable.ic_next)?.mutate()?.apply {
                setTint(palette.onSecondaryContainer)
            }
            if (nextIcon != null) {
                setCompoundDrawablesRelativeWithIntrinsicBounds(nextIcon, null, null, null)
                compoundDrawablePadding = layoutDp(6)
            }
        }
        addPressScale(nextExitButton)
        statusRow.addView(
            nextExitButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            ).apply { marginStart = layoutDp(12) },
        )
        // statusRow joins the root stack below, sequential after
        // the hero, not inside the key column.
        // The notification permission banner (issue 2): shown only
        // while connecting or connected with the permission denied,
        // because that is exactly when the missing persistent
        // notification matters. It lives in the sequential stack
        // directly below the status row (assembled further down),
        // never as an overlay on the hero section: on a fresh
        // install it used to sit behind the power key until the
        // permission was granted (user report, 2026-12-25).
        // Tapping the banner asks again, or opens the app's
        // notification settings when the system will not ask
        // anymore; the close sign dismisses it for this connection.
        notifNote = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = rounded(
                palette.surfaceContainerHigh,
                DesignTokens.Radius.Chip + 4,
                palette.outlineVariant,
            )
            setPaddingRelative(layoutDp(16), layoutDp(8), layoutDp(8), layoutDp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            contentDescription =
                L10n.t("Notifications are off. Tap to allow the persistent notification.")
            setHapticClickListener { askNotificationsAgain() }
        }
        notifNote.addView(
            TextView(this).startAligned(Gravity.CENTER_VERTICAL).apply {
                text = L10n.t("Notifications are off, so the persistent notification cannot show. Tap to allow.")
                textSize = ts(DesignTokens.Type.Small)
                setTextColor(palette.onSurfaceVariant)
                setLineSpacing(0f, 1.25f)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val notifClose = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(palette.onSurfaceVariant)
            setPadding(layoutDp(8), layoutDp(8), layoutDp(8), layoutDp(8))
            minimumWidth = mainBox()
            minimumHeight = mainBox()
            contentDescription = L10n.t("Close")
            setHapticClickListener {
                notifNoteDismissed = true
                preservedNotifDismissed = true
                notifDismissedPowerGen = Engine.powerIntentGeneration()
                preservedNotifDismissedPowerGen = notifDismissedPowerGen
                refresh()
            }
        }
        addPressScale(notifClose)
        notifNote.addView(
            notifClose,
            LinearLayout.LayoutParams(mainBox(), mainBox()),
        )
        keySection.addView(
            keyColumn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.CENTER },
        )
        // The status rectangle (item 1): one filled M3 card, three
        // lines. Line 1: flag + country. Line 2: exit IP + latency (or
        // the connect percentage while connecting). Line 3: the
        // cleanness gauge as a bar, Bettbox style, with the percent and
        // the level word. The whole rectangle opens the cleanness
        // sheet, as the old cleanness card did.
        // Vertically centered contents, optically (user
        // 2026-12-25): the first row is a touch-height box
        // with small text centered in it, the last row is
        // shorter, so centering the row group alone left
        // the glyphs sitting low in the card. The three
        // rows below share any extra card height equally
        // (wrap height plus equal weight, so natural
        // heights and touch targets never shrink), and
        // the card padding shifts the group up by half
        // the first-to-last internal whitespace difference.
        // Total vertical padding is unchanged, so the fit
        // budget stands in every tier, phase and language:
        // top and bottom are physical, RTL never mirrors
        // them, and the card is gone while disconnected.
        val statusOpticalShiftDp =
            ((mainFit.touchDp - mainFit.statusLine3Dp - 8) / 2)
                .coerceAtLeast(0)
        val statusTopPadDp =
            (mainFit.cardPadDp - statusOpticalShiftDp / 2)
                .coerceAtLeast(2)
        val statusBottomPadDp =
            2 * mainFit.cardPadDp - statusTopPadDp
        statusCard = filledCard().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = layoutDp(mainFit.statusCardDp)
            setPadding(
                layoutDp(16),
                layoutDp(statusTopPadDp),
                layoutDp(16),
                layoutDp(statusBottomPadDp),
            )
        }
        statusCard.contentDescription = L10n.t("Connection status. Tap for full IP information.")
        line1View = TextView(this).startAligned(Gravity.CENTER_VERTICAL).apply {
            // Start-aligned: in Persian the country name sits
            // at the right and its flag emoji, first in the
            // string, stands right of the name under the RTL
            // paragraph direction.
            textSize = ts(DesignTokens.Type.Status)
            fitText(ts(DesignTokens.Type.Status))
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
            minimumHeight = mainBox()
        }
        // Unicolor vector signs, tinted by state. Never emoji.
        starView = ImageView(this).apply {
            setImageResource(R.drawable.ic_star)
            setColorFilter(palette.onSurfaceVariant)
            alpha = 0.45f
            setPadding(mainBox() / 4, mainBox() / 4, mainBox() / 4, mainBox() / 4)
            minimumWidth = mainBox()
            minimumHeight = mainBox()
            contentDescription = L10n.t("Save this exit")
            visibility = View.INVISIBLE
            setHapticClickListener {
                Engine.toggleStarActive(this@MainActivity)
                refresh()
            }
        }
        pinView = ImageView(this).apply {
            setImageResource(R.drawable.ic_pin)
            setColorFilter(palette.onSurfaceVariant)
            alpha = 0.45f
            setPadding(mainBox() / 4, mainBox() / 4, mainBox() / 4, mainBox() / 4)
            minimumWidth = mainBox()
            minimumHeight = mainBox()
            contentDescription = L10n.t("Pin this exit")
            visibility = View.INVISIBLE
            setHapticClickListener {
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
        line1Row.addView(starView, LinearLayout.LayoutParams(mainBox(), mainBox()))
        line1Row.addView(pinView, LinearLayout.LayoutParams(mainBox(), mainBox()))
        statusCard.addView(
            line1Row,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ),
        )
        // Line 2 rides in a row with the live dot: the dot sits beside
        // the latency and pulses once per heartbeat update while
        // connected, so the line reads as alive, not static text.
        val line2Row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        liveDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.primary)
            }
            visibility = View.INVISIBLE
        }
        line2Row.addView(
            liveDot,
            LinearLayout.LayoutParams(layoutDp(8), layoutDp(8)).apply { marginEnd = layoutDp(8) },
        )
        line2View = TextView(this).startAligned(Gravity.CENTER_VERTICAL).apply {
            textSize = ts(DesignTokens.Type.Detail)
            fitText(ts(DesignTokens.Type.Detail))
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.25f)
            runCatching { fontFeatureSettings = "tnum" }
        }
        line2Row.addView(
            line2View,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        // The ping stands in a chip of its own at the logical
        // end of line 2 (user order 2026-12-28): in Persian
        // that is the left, exactly where the latency read
        // before, with the IP and live dot at the right. The
        // chip is clickable and measures the ping on tap
        // through Engine.manualPing; the card's own tap
        // (cleanness) never fires from the chip because the
        // chip consumes its click. Its height rides the
        // line 2 tier plus a small pad, so no fit tier grows
        // a new row.
        pingChip = TextView(this).centerAligned().apply {
            textSize = ts(DesignTokens.Type.Detail)
            fitText(ts(DesignTokens.Type.Detail))
            typeface = rajdhaniBold
            setTextColor(palette.primary)
            background = rounded(
                palette.surfaceContainerHigh,
                DesignTokens.Radius.Full,
                palette.outlineVariant,
            )
            setPadding(layoutDp(10), layoutDp(2), layoutDp(10), layoutDp(2))
            minimumHeight = layoutDp(mainFit.statusLine2Dp + 8)
            minWidth = layoutDp(64)
            maxLines = 1
            visibility = View.INVISIBLE
            contentDescription = L10n.t("Ping. Tap to measure.")
            runCatching { fontFeatureSettings = "tnum" }
            setHapticClickListener {
                if (!pingMeasuring && Engine.manualPing { delay ->
                        handler.post {
                            pingMeasuring = false
                            pingNoReply = delay < 0
                            if (alive()) refresh()
                        }
                    }
                ) {
                    pingMeasuring = true
                    pingNoReply = false
                    refresh()
                }
            }
        }
        addPressScale(pingChip)
        line2Row.addView(
            pingChip,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = layoutDp(8) },
        )
        line2Row.minimumHeight = layoutDp(mainFit.statusLine2Dp)
        statusCard.addView(
            line2Row,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { setMargins(0, layoutDp(4), 0, 0) },
        )
        line3Row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        percentView = TextView(this).startAligned(Gravity.CENTER_VERTICAL).apply {
            textSize = ts(DesignTokens.Type.Detail)
            // Fixed floor from the widest percent form so
            // the gauge beside it never jitters as digits
            // arrive; autosize in a wrap width did nothing.
            minWidth = layoutDp(44)
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
            runCatching { fontFeatureSettings = "tnum" }
        }
        line3Row.addView(percentView)
        levelView = TextView(this).startAligned(Gravity.CENTER_VERTICAL).apply {
            textSize = ts(DesignTokens.Type.Detail)
            fitText(ts(DesignTokens.Type.Detail))
            setTextColor(palette.onSurfaceVariant)
            // Capped share: a long level word shrinks
            // instead of squeezing the gauge to nothing.
            maxWidth = (windowWidthPx() * 0.34f).roundToInt()
        }
        line3Row.addView(levelView)
        // The gauge's gradient runs red to green: the filled part is
        // clipped at the cleanness percent, so a clean exit fills green.
        gaugeBar = GradientBar(Cleanness.gradientColors().reversedArray())
        line3Row.addView(
            gaugeBar.root,
            // Height at least the marker, so the ring is never
            // clipped by the bar's own row.
            LinearLayout.LayoutParams(
                0,
                layoutDp(16),
                1f,
            ).apply {
                marginStart = layoutDp(12)
            },
        )
        line3Row.minimumHeight = layoutDp(mainFit.statusLine3Dp)
        statusCard.addView(
            line3Row,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { setMargins(0, layoutDp(6), 0, 0) },
        )
        statusCard.setHapticClickListener { showCleannessSheet() }

        // Traffic widget (user redesign, 2026-12-13): only two
        // rectangles, SPEED and TOTAL, each with its word rotated
        // 270 degrees at the left and two horizontal signed lines
        // in front of it. No Traffic header, no Last 60 seconds;
        // the freed height goes to the plot. Download rides the
        // theme primary and upload its secondary everywhere, the
        // counters, the rectangles and the graph alike, so a
        // chosen accent recolors the whole widget in harmony.
        val trafficDownColor = palette.primary
        val trafficUpColor = palette.secondary
        trafficCard = filledCard().apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(palette.surfaceContainerLow, palette.surfaceContainer, palette.surfaceContainerHigh),
            ).apply {
                cornerRadius = dp(DesignTokens.Radius.Card).toFloat()
                setStroke(dp(1), palette.outlineVariant)
            }
            minimumHeight = layoutDp(mainFit.trafficCardDp)
            setPadding(layoutDp(16), layoutDp(mainFit.cardPadDp), layoutDp(16), layoutDp(mainFit.cardPadDp))
            isClickable = true
            contentDescription = L10n.t("Traffic. Tap for speed test.")
            setHapticClickListener { showSpeedTestSheet() }
        }
        fun tintOf(color: Int): Int = Color.argb(
            if (darkMode) 36 else 24, Color.red(color), Color.green(color), Color.blue(color),
        )
        fun glowOf(color: Int, alpha: Int): Int = Color.argb(
            alpha, Color.red(color), Color.green(color), Color.blue(color),
        )
        // One rectangle: vertical word at the left, two signed
        // horizontal lines filling the rest of the width.
        fun trafficRectangle(
            word: String, wordColor: Int,
        ): Pair<LinearLayout, Pair<TextView, TextView>> {
            val rect = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(tintOf(wordColor), DesignTokens.Radius.Chip + 4, glowOf(wordColor, if (darkMode) 90 else 55))
                setPaddingRelative(layoutDp(6), layoutDp(8), layoutDp(12), layoutDp(8))
            }
            val wordHolder = FrameLayout(this)
            wordHolder.addView(TextView(this).centerAligned().apply {
                text = L10n.t(word)
                textSize = ts(DesignTokens.Type.Label + 1f)
                // Fixed holder, every language: the word
                // autosizes inside it instead of clipping
                // at the holder edge.
                fitText(ts(DesignTokens.Type.Label + 1f))
                typeface = rajdhaniBold
                letterSpacing = if (L10n.language == L10n.ENGLISH) 0.22f else 0f
                setTextColor(wordColor)
                neonShadow(5, wordColor, 140, 65)
                // Persian vertical words flip 180 degrees
                // from English so they read in RTL direction
                // (user order 2026-12-13).
                rotation = if (L10n.isFa) 90f else 270f
                // Rotated, the word's length stands
                // vertical: at compact tiers the rectangle
                // is shorter than the holder and the ends
                // clipped. Scale the whole word to the
                // rectangle height it truly has.
                val wordScale = minOf(
                    1f,
                    (mainFit.trafficRectsDp - 16).coerceAtLeast(24) / 72f,
                )
                scaleX = wordScale
                scaleY = wordScale
                contentDescription = L10n.t(word)
            }, FrameLayout.LayoutParams(
                    layoutDp((72 * AdaptivePolicy.holderScale(resources.configuration.fontScale)).roundToInt()),
                    layoutDp((24 * AdaptivePolicy.holderScale(resources.configuration.fontScale)).roundToInt()),
                    Gravity.CENTER,
                ))
            rect.addView(wordHolder, LinearLayout.LayoutParams(layoutDp(28), LinearLayout.LayoutParams.MATCH_PARENT))
            val lines = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            fun signedLine(sign: String, color: Int): TextView {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    // Signs at the left in both languages
                    // (user report 2026-12-13); the counter
                    // follows the sign: Persian number, then
                    // English unit.
                    layoutDirection = View.LAYOUT_DIRECTION_LTR
                }
                row.addView(TextView(this).startAligned().apply {
                    text = sign
                    textSize = ts(DesignTokens.Type.Status + 2f)
                    maxLines = 1
                    typeface = rajdhaniBold
                    setTextColor(color)
                    neonShadow(6, color, 150, 70)
                })
                val value = TextView(this).ltrAligned(Gravity.CENTER_VERTICAL).apply {
                    text = "0 B"
                    // Counter paragraph is LTR in both
                    // languages so the visual order is sign,
                    // Persian number, English unit, never
                    // bidi-reordered (user order 2026-12-13).
                    textSize = ts(DesignTokens.Type.Status + 2f)
                    fitText(ts(DesignTokens.Type.Status + 2f))
                    typeface = rajdhaniBold
                    setTextColor(color)
                    neonShadow(6, color, 150, 70)
                    // Numbers sit a tad right of their sign, the
                    // same fraction of the window in both
                    // rectangles, so SPEED and TOTAL align
                    // respectively with breathing room from
                    // each rectangle's border (user, 2026-12-13).
                    setPaddingRelative(layoutDp(12), 0, 0, 0)
                    runCatching { fontFeatureSettings = "tnum" }
                }
                row.addView(value, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                lines.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
                return value
            }
            val down = signedLine("↓", trafficDownColor)
            val up = signedLine("↑", trafficUpColor)
            rect.addView(lines, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            return rect to (down to up)
        }
        val trafficRects = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            // The traffic widget is an LTR island by design
            // (SPEED left, TOTAL right, vertical word at each
            // rect's left, signed rows already LTR, graph is
            // an LTR time plot). Inheriting Persian RTL
            // swapped the rects and put labels at the inner
            // right edge with values far left (2026-12-25).
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        val (speedRect, speedValues) = trafficRectangle("SPEED", trafficDownColor)
        trafficDownView = speedValues.first
        trafficUpView = speedValues.second
        trafficRects.addView(
            speedRect,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                .apply { marginEnd = layoutDp(8) },
        )
        val (totalRect, totalValues) = trafficRectangle("TOTAL", trafficUpColor)
        trafficTotalDownView = totalValues.first
        trafficTotalUpView = totalValues.second
        trafficRects.addView(totalRect, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        trafficRects.minimumHeight = layoutDp(mainFit.trafficRectsDp)
        trafficCard.addView(
            trafficRects,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        trafficGraph = TrafficGraphView(trafficDownColor, trafficUpColor, palette.tertiary, palette.outlineVariant).apply {
            contentDescription = L10n.t("Traffic graph, last 60 seconds")
        }
        // The plot is the flexible part: it takes every pixel the
        // weighted card gains on a tall window, and its logical
        // minimum steps down by fit tier instead of squeezing
        // the counters; ultra tier stands the plot down.
        trafficGraph.minimumHeight = layoutDp(mainFit.graphDp)
        // Ultra tier: the plot stands down so every card
        // fits the short window; counters stay.
        if (mainFit.graphDp == 0) trafficGraph.visibility = View.GONE
        trafficCard.addView(
            trafficGraph,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                .apply { topMargin = layoutDp(8) },
        )

        // Country card above the footer: the sole always-dark
        // card (user order 2026-12-25). In light mode it alone
        // reads from the dark counterpart of the standing
        // accent, because the flag wash on a light surface
        // washed out to a faint tint while the dark card read
        // fine. Every other surface keeps the standing theme.
        // The whole flag fits inside the card height at the
        // trailing end and melts toward the words under a
        // dark scrim, so the label and value stay legible
        // over any flag; the text column caps at 62% of the
        // card. No chevron or spacer stands over the flag
        // (user order 2026-12-25). No
        // proven or selected country, no flag: the plain dark
        // card stands.
        val countryPalette = if (darkMode) palette else {
            DesignTokens.themedPalette(
                DesignTokens.ThemeMode.DARK, Engine.pureBlack(this), true,
                DesignTokens.accentById(Engine.appAccentId(this)), this,
            )
        }
        val countryCard = FrameLayout(this).apply {
            minimumHeight = layoutDp(mainFit.countryDp)
            background = rounded(
                countryPalette.surfaceContainer,
                DesignTokens.Radius.Card,
                countryPalette.outlineVariant,
            )
            contentDescription = L10n.t("Exit country. Tap to choose.")
        }
        flagWashView = FlagWashView(
            this, countryPalette.surfaceContainer, densityDpi,
            dp(DesignTokens.Radius.Card).toFloat(),
        ).apply {
            // No bundled asset for the code: repaint so the
            // country value takes its flag emoji back instead
            // of standing flagless over a plain card.
            onUnavailable = { refresh() }
        }
        countryCard.addView(
            flagWashView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        val countryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // weightSum makes the 0.62 text weight a real
            // 62 percent column; without it the sole weighted
            // child took the full width over the flag melt.
            weightSum = 1f
            setPadding(layoutDp(16), layoutDp(mainFit.cardPadDp), layoutDp(16), layoutDp(mainFit.cardPadDp))
        }
        // The text row sizes the card (wrap height, centered
        // in the card minimum): a MATCH_PARENT row inside a
        // wrap-content FrameLayout is measured AT_MOST the
        // whole body and ballooned the card to half the
        // screen with the flag wash (2026-12-25). Only the
        // wash stretches MATCH_PARENT, and it measures zero.
        countryCard.addView(
            countryRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL,
            ),
        )
        val countryTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        countryTexts.addView(
            TextView(this).startAligned().apply {
                text = L10n.t("EXIT COUNTRY")
                textSize = ts(DesignTokens.Type.Label)
                fitText(ts(DesignTokens.Type.Label))
                typeface = rajdhaniBold
                setTextColor(countryPalette.onSurfaceVariant)
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        countryValueView = TextView(this).startAligned().apply {
            textSize = ts(DesignTokens.Type.Body)
            fitText(ts(DesignTokens.Type.Body))
            setTextColor(countryPalette.onSurface)
            setPadding(0, layoutDp(2), 0, 0)
        }
        countryTexts.addView(
            countryValueView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        countryRow.addView(
            countryTexts,
            LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT,
                FlagWashPolicy.TEXT_WIDTH_FRACTION,
            ),
        )
        countryCard.setHapticClickListener { showCountryDialog() }
        addPressScale(countryCard)

        // Footer at the very bottom, under the country card
        // (user order 2026-12-20): one small centered line in
        // every language, the whole sentence first and the
        // lion-and-sun flag right after it in reading order, so
        // Persian mirrors the flag to the left of the words. It
        // is a fixed row in the stack, never an overlay: fit
        // tiers keep it on screen, and the content end
        // padding keeps its resting place clear of the
        // transparent navigation bar. On a narrow window or at
        // a large font scale the sentence shrinks a little
        // instead of wrapping or pushing the flag off the row.
        val footerText = L10n.t("Made with love ♥️ in Iran")
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            contentDescription = footerText
            layoutDirection = if (L10n.isFa) {
                View.LAYOUT_DIRECTION_RTL
            } else {
                View.LAYOUT_DIRECTION_LTR
            }
        }
        val footerLabel = TextView(this).centerAligned().apply {
            text = footerText
            textSize = ts(DesignTokens.Type.Small)
            maxLines = 2
            ellipsize = null
            typeface = bodyFont
            setTextColor(palette.onSurfaceVariant)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        footer.addView(
            footerLabel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        footer.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_flag_lion_sun)
                scaleType = ImageView.ScaleType.FIT_XY
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            // The flag asset is 1050 by 600, so 21 by 12
            // keeps its exact proportions at footer size.
            LinearLayout.LayoutParams(layoutDp(21), layoutDp(12)).apply {
                marginStart = layoutDp(6)
            },
        )
        // One line, always: measure the sentence at its full
        // size against the row the window actually gave it
        // (portrait, landscape right column and split windows
        // all land here) and step the size down only as far
        // as the fit needs, never below a readable floor.
        footer.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val available = right - left - layoutDp(21) - layoutDp(6)
            if (available > 0) {
                // Constrained width, so at the readable
                // floor the sentence wraps to a second
                // line instead of clipping both ends.
                if (footerLabel.maxWidth != available) {
                    footerLabel.maxWidth = available
                }
                val base = ts(DesignTokens.Type.Small)
                val paint = TextPaint(footerLabel.paint).apply {
                    textSize = base * resources.displayMetrics.scaledDensity
                }
                val desired = paint.measureText(footerText)
                val fitted = AdaptivePolicy.fitTextSp(base, desired, available)
                if (kotlin.math.abs(footerLabel.textSize /
                        resources.displayMetrics.scaledDensity - fitted) > 0.05f
                ) {
                    footerLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, fitted)
                }
            }
        }
        // Assembly by window size class. Weights distribute only
        // the height left after logical minimums, gaps and insets;
        // nothing is sized from the full window and nothing shrinks
        // below its logical height. The original disconnected
        // screen stands header, key, country card and footer
        // only (user order 2026-12-25): refresh() collapses the
        // status row, banner, status card and traffic card while
        // Off, and the key section alone takes the freed weight,
        // so the button fills its section at proper size with no
        // empty slack and no other card. Connecting, connected
        // and failed restore the weighted status and traffic
        // cards exactly as assembled here.
        statusRow.minimumHeight = mainBox()
        if (mainTwoColumn) {
            // Power left, everything else in the fitted right
            // column (user choice, 2026-12-16).
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
            }
            val rightColumn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                // End padding inside the scrolled column:
                // the inset listener raises it by the
                // navigation inset, so the footer rests
                // clear of the pill at maximum scroll
                // while cards draw behind it on the way.
                setPadding(0, 0, 0, layoutDp(mainFit.rootPadDp + 4))
                // Column minimum is its budget share
                // plus the end padding, so a short
                // landscape window scrolls the column
                // at natural card heights instead of
                // squeezing the weighted cards, and
                // swipe up on any card takes the
                // gesture. The inset listener raises
                // this by the navigation inset.
                minimumHeight = layoutDp(
                    mainFit.contentBudgetDp(
                        true,
                        !notificationsGranted() && !notifNoteDismissed,
                    ) - maxOf(mainFit.headerDp, mainFit.headerFloorDp) - mainFit.gapDp,
                ) + layoutDp(mainFit.rootPadDp + 4)
            }
            mainRightColumn = rightColumn
            rightColumn.addView(
                statusRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            // Notification banner below the status row, in the
            // fitted column: never over the power key.
            rightColumn.addView(
                notifNote,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
            rightColumn.addView(
                statusCard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    // Zero height plus weight, the
                    // platform road: the body height is
                    // exact, so weights share it in the
                    // standing proportions. Wrap height
                    // plus weight broke that contract on
                    // device (2026-12-25): the traffic
                    // card took most of the screen and
                    // the hero and status card were
                    // squeezed out. Scroll range never
                    // comes from wrap weights; it comes
                    // from the stack minimum height
                    // below, so overflow past the window
                    // is real range the finger can take
                    // from any card.
                    0,
                    1.15f,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
            rightColumn.addView(
                trafficCard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    // Zero height plus weight, the
                    // platform road: the body height is
                    // exact, so weights share it in the
                    // standing proportions. Wrap height
                    // plus weight broke that contract on
                    // device (2026-12-25): the traffic
                    // card took most of the screen and
                    // the hero and status card were
                    // squeezed out. Scroll range never
                    // comes from wrap weights; it comes
                    // from the stack minimum height
                    // below, so overflow past the window
                    // is real range the finger can take
                    // from any card.
                    0,
                    1.3f,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
            rightColumn.addView(
                countryCard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
            rightColumn.addView(
                footer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
            // Right column scrolls at natural card heights,
            // the initial landscape road (user order
            // 2026-12-25): fill-viewport stretches the column
            // to the body height when the cards fit, so the
            // weighted status and traffic cards flex and
            // country and footer keep the bottom; when the
            // minimums exceed the little landscape height,
            // the column stands taller and scrolls, power
            // key fixed beside it. Physical left and right
            // in both languages: in RTL the horizontal row
            // lays out from the right, so the scroll column
            // is added first to land on the right and the
            // power key second to land on the left.
            val rightScroll = ScrollView(this).apply {
                isFillViewport = true
                overScrollMode = View.OVER_SCROLL_NEVER
                // No clip dam in landscape either: cards
                // scroll behind the transparent navigation
                // bar, the column end padding rests the
                // footer clear of it.
                clipChildren = false
                clipToPadding = false
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                addView(
                    rightColumn,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            if (L10n.isFa) {
                body.addView(
                    rightScroll,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.58f)
                        .apply { marginEnd = layoutDp(16) },
                )
                body.addView(
                    keySection,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.42f),
                )
            } else {
                body.addView(
                    keySection,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.42f),
                )
                body.addView(
                    rightScroll,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.58f)
                        .apply { marginStart = layoutDp(16) },
                )
            }
            // Cards stand over the hero glow overflow in
            // both languages: sibling order flipped with
            // RTL and the glow washed over the cards.
            rightScroll.bringToFront()
            root.addView(
                body,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    // Zero height plus weight, the
                    // platform road: the body height is
                    // exact, so weights share it in the
                    // standing proportions. Wrap height
                    // plus weight broke that contract on
                    // device (2026-12-25): the traffic
                    // card took most of the screen and
                    // the hero and status card were
                    // squeezed out. Scroll range never
                    // comes from wrap weights; it comes
                    // from the stack minimum height
                    // below, so overflow past the window
                    // is real range the finger can take
                    // from any card.
                    0,
                    1f,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
        } else {
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
            }
            body.addView(
                keySection,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    // Zero height plus weight, the
                    // platform road: the body height is
                    // exact, so weights share it in the
                    // standing proportions. Wrap height
                    // plus weight broke that contract on
                    // device (2026-12-25): the traffic
                    // card took most of the screen and
                    // the hero and status card were
                    // squeezed out. Scroll range never
                    // comes from wrap weights; it comes
                    // from the stack minimum height
                    // below, so overflow past the window
                    // is real range the finger can take
                    // from any card.
                    0,
                    2.6f,
                ),
            )
            body.addView(
                statusRow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
            // Notification banner below the status row, in the
            // sequential stack: never over the power key. Gone
            // collapses its margin with it, so the stack does not
            // jump when the permission is granted or dismissed.
            body.addView(
                notifNote,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
            body.addView(
                statusCard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    // Zero height plus weight, the
                    // platform road: the body height is
                    // exact, so weights share it in the
                    // standing proportions. Wrap height
                    // plus weight broke that contract on
                    // device (2026-12-25): the traffic
                    // card took most of the screen and
                    // the hero and status card were
                    // squeezed out. Scroll range never
                    // comes from wrap weights; it comes
                    // from the stack minimum height
                    // below, so overflow past the window
                    // is real range the finger can take
                    // from any card.
                    0,
                    1.4f,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
            body.addView(
                trafficCard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    // Zero height plus weight, the
                    // platform road: the body height is
                    // exact, so weights share it in the
                    // standing proportions. Wrap height
                    // plus weight broke that contract on
                    // device (2026-12-25): the traffic
                    // card took most of the screen and
                    // the hero and status card were
                    // squeezed out. Scroll range never
                    // comes from wrap weights; it comes
                    // from the stack minimum height
                    // below, so overflow past the window
                    // is real range the finger can take
                    // from any card.
                    0,
                    1.7f,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
            body.addView(
                countryCard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
            body.addView(
                footer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
            root.addView(
                body,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    // Zero height plus weight, the
                    // platform road: the body height is
                    // exact, so weights share it in the
                    // standing proportions. Wrap height
                    // plus weight broke that contract on
                    // device (2026-12-25): the traffic
                    // card took most of the screen and
                    // the hero and status card were
                    // squeezed out. Scroll range never
                    // comes from wrap weights; it comes
                    // from the stack minimum height
                    // below, so overflow past the window
                    // is real range the finger can take
                    // from any card.
                    0,
                    1f,
                ).apply { setMargins(0, mainGap, 0, 0) },
            )
        }

        localeTextDirection(mainOuter)
        setContentView(mainOuter)
        mainOuter.requestApplyInsets()
        // A blocking announcement fetched in an earlier
        // session stands ready from the persisted cache
        // before this screen can be tapped: power reads the
        // pending flag from the first frame, and the launch
        // post below shows the dialogue before any connect.
        refreshPendingBlockingAnnouncement()
        refresh()
        // First run only: the notice explains why the first tries
        // can be slow or fail, before the user ever taps connect.
        // Posted so the activity is resumed when the panel opens;
        // the once-ever flag inside keeps recreation, theme and
        // language switches from ever showing it twice. It opens
        // before the update check can stack anything over it: the
        // check's own overlay guard keeps it quiet meanwhile.
        handler.post {
            restorePreservedOverlays()
            announcementLaunchReady = true
            maybeShowFirstRunNotice()
            // Before the user connects, and before the update
            // dialogue can take the screen: a standing
            // blocking announcement shows now, unless a
            // restored overlay or the first-run notice holds
            // the screen, in which case its dismissal offers
            // it. Already connected at launch (always-on, a
            // live session returned to) still resolves it now;
            // disconnect stays possible only through resolving
            // it, never around it.
            offerBlockingAnnouncement(atLaunch = true)
        }
        maybeAutoUpdateCheck()
        // Already connected when the screen opens (returning to
        // a live session, or recreation): the entering edge
        // below will not fire again, so ask here. The session
        // flags inside keep recreation from duplicating the
        // launch check, its one connected retry, or the
        // announcement ask, and the announcement throttle
        // keeps this from ever hammering GitHub.
        if (Engine.phase == Engine.Phase.CONNECTED) {
            scheduleUpdateRetryIfConnected()
            handler.post { maybeCheckAnnouncements() }
        }
    }

    // ---------------------------------------------------------- lifecycle
    // Start and resume repaint from Engine and recheck battery
    // exemption; stop halts ticker, polls and every animator so
    // nothing burns battery unseen. Destroy captures overlays
    // only on configuration change, else clears preserved state.
    override fun onResume() {
        super.onResume()
        // Audit C5: returning to the app rechecks the chain.
        Engine.onWake()
        // Returning from the battery settings: the entry hides
        // itself as soon as the exemption stands, no reopening
        // the panel, no nagging after the fix. Rechecked on
        // BatteryRoadPolicy's bounded schedule because some
        // OEM ROMs publish the new fact after onResume.
        scheduleBatteryRechecks()
        // Returning from Developer options: the mock app
        // check is a read, rechecked on resume so the
        // Location standing line corrects itself. A fresh
        // grant also reconciles at once: picking WayOut as
        // the mock app while connected must apply the spoof
        // on return, not wait for the next exit change
        // while the line reads applying forever.
        gpsStandingRefresh?.invoke()
        reconcileGpsOnReturn()
    }

    /**
     * No-session GPS reconcile off the main thread: it
     * takes binder calls into the location service, and
     * onResume and the settings tick must not wait on
     * them. Application context, so recreation during
     * the work cannot strand it on a dead activity.
     */
    private fun reconcileGpsNoSessionAsync() {
        val appContext = applicationContext
        Thread({
            runCatching { GpsSpoof.reconcileNoSession(appContext) }
        }, "wayout-gps-reconcile").apply { isDaemon = true }.start()
    }

    private fun reconcileGpsOnReturn() {
        if (!Engine.gpsEnabled(this)) return
        val sessionStanding = Engine.phase != Engine.Phase.OFF &&
            Engine.phase != Engine.Phase.FAILED
        if (!sessionStanding) {
            if (GpsSpoof.standing ==
                GpsSpoofPolicy.Standing.APPLIED
            ) {
                reconcileGpsNoSessionAsync()
            }
            return
        }
        if (GpsSpoof.isMockApp(this) &&
            GpsSpoof.standing != GpsSpoofPolicy.Standing.APPLIED
        ) {
            runCatching {
                startForegroundService(
                    Intent(this, WayOutVpnService::class.java)
                        .setAction(WayOutVpnService.ACTION_GPS_RECONCILE),
                )
            }
        }
    }

    private fun refreshBatteryEntry() {
        batteryEntry?.visibility =
            if (BatteryReliability.isUnrestricted(this)) View.GONE else View.VISIBLE
    }

    private fun scheduleBatteryRechecks() {
        cancelBatteryRechecks()
        if (batteryEntry == null) return
        for (delayMs in BatteryRoadPolicy.recheckDelaysMs) {
            val recheck = Runnable { refreshBatteryEntry() }
            batteryRechecks.add(recheck)
            if (delayMs == 0L) handler.post(recheck)
            else handler.postDelayed(recheck, delayMs)
        }
    }

    private fun cancelBatteryRechecks() {
        for (recheck in batteryRechecks) handler.removeCallbacks(recheck)
        batteryRechecks.clear()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The system dialog can hand focus back after resume;
        // that edge is another honest moment to reread the fact.
        if (hasFocus) {
            refreshBatteryEntry()
            gpsStandingRefresh?.invoke()
        }
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        sharePoll?.let { poll ->
            handler.removeCallbacks(poll)
            handler.postDelayed(poll, 700)
        }
        // Returning to the app is not a state landing: drop the
        // haptic comparison and the ring entry edge, so reopening
        // on a connected session plays no haptic and no burst for a
        // transition that happened while away.
        lastHapticPhase = null
        lastRingPhase = Engine.phase
        if (::heroKey.isInitialized) heroKey.setMotionEnabled(true)
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        connectionsTickRestart?.invoke()
        if (::pulseRing.isInitialized) updateRings(force = true, displayPhase = apparentPhase())
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Reconstructible caches only: the built-in seed text
        // is megabytes held for a fallback read and re-reads
        // from its asset on demand, so it goes first under
        // real pressure. Preserved overlay and session state
        // is the user's standing place, never a cache, and
        // stands. A connect already holding the seed string
        // keeps its own reference; only the cached copy drops.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            ListSeed.releaseCachedText()
        }
    }

    override fun onDestroy() {
        // The retry timer rides this activity's handler and
        // dies with it below; clearing the scheduled flag is
        // the truth that lets the next activity re-schedule
        // the still-armed retry instead of trusting a timer
        // that no longer stands.
        updateRetryScheduled = false
        if (isChangingConfigurations) {
            preservingOverlays = true
            for (capture in overlayCaptures.values.toList()) {
                runCatching { capture() }
            }
        } else {
            // Not a recreation: the next open is a new
            // session, so its launch check runs again and a
            // failure there may arm its own one retry. An
            // armed retry and a pending offer carry over:
            // both are already-earned facts, and the next
            // launch check ending well clears them.
            updateAutoCheckStarted = false
            updateRetrySpent = false
            preservedOverlayStack.clear()
            preservedSettings = null
            preservedCountry = null
            preservedAddSubscription = null
            preservedHistoryScrollY = null
            preservedHistoryPinned = null
            preservedCleanness = null
            preservedUpdateInfo = null
            preservedAnnouncement = null
            preservedAnnouncementDismissRemainingMs = null
            donationFromAnnouncementOpen = false
            preservedAnnouncementSupportChosen = false
            preservedScrollY.clear()
        }
        // Every dialog window goes down with the activity. A sheet
        // left showing across recreation leaks its window and its
        // dismiss later throws BadToken on the dead token.
        handler.removeCallbacksAndMessages(null)
        sharePoll = null
        speedSheetSync = null
        cleannessSheetSync = null
        gamingSheetSync = null
        for (sheet in liveSheets.toList()) sheet.dismissNow()
        for (panel in livePanels.toList()) panel.dismissNow()
        liveSheets.clear()
        livePanels.clear()
        pendingScanTarget = null
        pulseAnimator?.cancel()
        burstAnimator?.cancel()
        dotAnimator?.cancel()
        glowAnimator?.cancel()
        pingAnimator?.cancel()
        connectAnimator?.cancel()
        super.onDestroy()
    }

    override fun onStop() {
        cancelBatteryRechecks()
        activityStarted = false
        handler.removeCallbacks(ticker)
        // The share panel poll renders a QR nobody can see while
        // stopped; it resumes from onStart if the panel is open.
        sharePoll?.let { handler.removeCallbacks(it) }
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
        pingAnimator = null
        // Snap, never freeze mid-tween: the latency number
        // and the dot land on their standing values, so a
        // return never shows a half-tweened measurement
        // the heartbeat has already replaced.
        if (pingTarget > 0) pingShown = pingTarget
        if (::liveDot.isInitialized) liveDot.alpha = 1f
        // The connect creep paints through its animator; stopped
        // means still, and refresh restarts it on return.
        connectAnimator?.cancel()
        connectAnimator = null
        connectTarget = -1f
        super.onStop()
    }

    // ------------------------------------------------- rings, dot, press

    /**
     * Drives the key rings from the phase. CONNECTED (which means
     * proven) is the only state the pulse and burst run in:
     * entering it fires the one-shot burst once, then the
     * heartbeat pulse owns the state, on the same 2.6 s
     * double-beat cycle as the key itself, the initial gentle
     * animation approved on device 2026-12-17. Everything
     * animates view properties only (scale and alpha,
     * composited), so the cost is the compositor's, not the
     * app's, and nothing redraws or lays out per frame.
     */
    private fun updateRings(
        force: Boolean = false,
        displayPhase: Engine.Phase = Engine.phase,
    ) {
        if (!::pulseRing.isInitialized) return
        val phase = displayPhase
        val entering = phase == Engine.Phase.CONNECTED && lastRingPhase != Engine.Phase.CONNECTED
        // Ambient level re-read on every refresh: battery
        // saver or low RAM toggled mid-session stands the
        // pulse and hero still (or wakes them) at
        // once, not at the next phase change.
        val ambient = ambientLevel()
        val ambientChanged = ambient != lastAmbientLevel
        if (ambientChanged) {
            lastAmbientLevel = ambient
            if (::heroKey.isInitialized) {
                heroKey.setAmbientStatic(
                    ambient == AdaptivePolicy.Ambient.STATIC,
                )
            }
        }
        if (!force && !entering && !ambientChanged &&
            phase == lastRingPhase
        ) return
        lastRingPhase = phase
        if (phase != Engine.Phase.CONNECTED) {
            stopPulse()
        } else {
            if (entering) {
                fireBurst()
                // Connected and proven: the announcement check rides
                // the tunnel now, behind live traffic, never in the
                // connect path itself. The one update retry a
                // failed launch check armed rides the same moment,
                // staggered further behind live traffic inside.
                scheduleUpdateRetryIfConnected()
                handler.post { maybeCheckAnnouncements() }
            }
            startPulse()
        }
    }

    private fun startPulse() {
        pulseRing.visibility = View.VISIBLE
        if (!ValueAnimator.areAnimatorsEnabled() ||
            ambientLevel() == AdaptivePolicy.Ambient.STATIC
        ) {
            // Reduced motion: a static green ring at rest alpha, and
            // nothing runs. It keeps the heartbeat's wider diameter,
            // a little farther outside the button (user order,
            // 2026-12-17).
            pulseAnimator?.cancel()
            pulseAnimator = null
            pulseRing.scaleX = 1.04f
            pulseRing.scaleY = 1.04f
            pulseRing.alpha = 0.85f
            return
        }
        if (pulseAnimator?.isRunning == true) return
        pulseRing.scaleX = 1.04f
        pulseRing.scaleY = 1.04f
        fun beatHolder(property: android.util.Property<View, Float>, rest: Float, first: Float, second: Float) =
            PropertyValuesHolder.ofKeyframe(
                property,
                Keyframe.ofFloat(0f, rest),
                Keyframe.ofFloat(0.11f, first),
                Keyframe.ofFloat(0.23f, rest + (first - rest) * 0.25f),
                Keyframe.ofFloat(0.33f, second),
                Keyframe.ofFloat(0.58f, rest),
                Keyframe.ofFloat(1f, rest),
            )
        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            pulseRing,
            beatHolder(View.SCALE_X, 1.04f, 1.095f, 1.072f),
            beatHolder(View.SCALE_Y, 1.04f, 1.095f, 1.072f),
            beatHolder(View.ALPHA, 0.30f, 0.90f, 0.62f),
        ).apply {
            duration = 2600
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

    /**
     * The one-shot burst on entering CONNECTED: the orbit lands
     * as a double-beat shockwave, out to 1.42 in about 900 ms,
     * once per connect, then the heartbeat pulse owns the state.
     */
    private fun fireBurst() {
        if (!ValueAnimator.areAnimatorsEnabled() ||
            ambientLevel() == AdaptivePolicy.Ambient.STATIC
        ) return
        burstAnimator?.cancel()
        burstRing.visibility = View.VISIBLE
        burstRing.scaleX = 1f
        burstRing.scaleY = 1f
        burstRing.alpha = 0.8f
        fun burstHolder(property: android.util.Property<View, Float>, values: FloatArray) =
            PropertyValuesHolder.ofKeyframe(
                property,
                Keyframe.ofFloat(0f, values[0]),
                Keyframe.ofFloat(0.18f, values[1]),
                Keyframe.ofFloat(0.34f, values[2]),
                Keyframe.ofFloat(1f, values[3]),
            )
        burstAnimator = ObjectAnimator.ofPropertyValuesHolder(
            burstRing,
            burstHolder(View.SCALE_X, floatArrayOf(1f, 1.18f, 1.23f, 1.42f)),
            burstHolder(View.SCALE_Y, floatArrayOf(1f, 1.18f, 1.23f, 1.42f)),
            burstHolder(View.ALPHA, floatArrayOf(0.9f, 0.62f, 0.78f, 0f)),
        ).apply {
            duration = 900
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
            duration = DesignTokens.Motion.FadeMs
            interpolator = DesignTokens.Motion.standardDecelerate()
            start()
        }
    }

    /**
     * The OS animator duration scale, applied exactly once
     * to the roads the OS does not scale itself: the sheet
     * OverScroller settle and handler delays timed to an
     * exit. ValueAnimator and ViewPropertyAnimator already
     * multiply by this scale inside the platform, so their
     * durations are never passed through here; that would
     * double-scale. Scale 0 never reaches here, the
     * areAnimatorsEnabled gates snap instantly first.
     */
    private fun osScaledMs(baseMs: Long): Long {
        val scale = if (Build.VERSION.SDK_INT >= 33) {
            ValueAnimator.getDurationScale()
        } else {
            Settings.Global.getFloat(
                contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
        }
        return (baseMs * scale).toLong()
    }

    /**
     * Press feedback: a slight scale to 0.98 on touch down and back on
     * release, alongside whatever ripple the view already carries. The
     * listener never consumes the event, so clicks and ripples behave
     * exactly as before.
     */
    /**
     * The one button haptic (user orders 2026-12-25): every
     * button, tab, chip, header icon, card, entry, selector
     * and dialogue action in the app plays the main power
     * button haptic exactly, CONFIRM on API 30+, LONG_PRESS
     * below, once per tap. Every click listener goes through
     * setHapticClickListener; the only plain setOnClickListener
     * sites left are the switch rows, whose flip buzzes once
     * in the checked-change road instead, so a row tap and a
     * direct switch tap each buzz exactly once, never twice.
     * The expand road (animateSubmenuBody) is silent: the
     * tap that opened or closed the card already buzzed here.
     */
    private fun View.playMainHaptic() {
        // Background gate: a landing, a programmatic click
        // or a switch flip behind a stopped activity must
        // not buzz in the user's pocket for a screen nobody
        // is touching.
        if (!activityStarted) return
        performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 30) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.LONG_PRESS
            },
        )
    }

    private fun View.setHapticClickListener(action: () -> Unit) {
        // Keyboard road: every clickable surface takes
        // focus, so Tab and Enter reach the same actions a
        // finger does. Touch mode focus is unchanged.
        isFocusable = true
        setOnClickListener {
            // A programmatic click with no finger behind it
            // (the restored cleanness check) must not buzz.
            if (suppressHapticOnce === this) {
                suppressHapticOnce = null
            } else {
                playMainHaptic()
            }
            action()
        }
    }

    private fun addPressScale(view: View) {
        view.setOnTouchListener { v, event ->
            if (ValueAnimator.areAnimatorsEnabled()) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN ->
                        v.animate().scaleX(0.98f).scaleY(0.98f).setDuration(DesignTokens.Motion.PressMs).setInterpolator(DesignTokens.Motion.emphasized()).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL,
                    MotionEvent.ACTION_POINTER_UP ->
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
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                palette.surfaceContainer,
                DesignTokens.stateLayer(palette.surfaceContainer, palette.tertiary, 0.07f),
            ),
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(DesignTokens.Radius.Card).toFloat()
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
        val sky = palette.secondary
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
                gradientRadius = windowWidthPx() * 0.95f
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
        val alphas = AdaptivePolicy.glowAlphas(darkMode, densityDpi)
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
            // Three stops with their positions in the one
            // founded call (setColors with offsets, API 29,
            // the app floor): the middle stop carries the
            // falloff so a low bit depth panel does not band
            // the wash. GradientDrawable has no separate
            // positions setter.
            setColors(
                intArrayOf(
                    Color.argb(alphas[0], Color.red(color), Color.green(color), Color.blue(color)),
                    Color.argb(alphas[1], Color.red(color), Color.green(color), Color.blue(color)),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.55f, 1f),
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
        if (color == glowColorShown) {
            // Same color, but a cancelled crossfade (stop, a
            // rapid tap back) can leave both washes partway:
            // with no animator running, settle the alphas
            // instead of standing stale under the key.
            if (glowAnimator?.isRunning != true &&
                ::glowFront.isInitialized && ::glowBack.isInitialized
            ) {
                val shownGlow = if (glowOnFront) glowFront else glowBack
                val hiddenGlow = if (glowOnFront) glowBack else glowFront
                if (shownGlow.alpha != 1f || hiddenGlow.alpha != 0f) {
                    shownGlow.alpha = 1f
                    hiddenGlow.alpha = 0f
                }
            }
            return
        }
        glowColorShown = color
        val incoming = if (glowOnFront) glowBack else glowFront
        val outgoing = if (glowOnFront) glowFront else glowBack
        glowAnimator?.cancel()
        incoming.background = glowDrawable(color)
        glowOnFront = !glowOnFront
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            incoming.alpha = 1f
            outgoing.alpha = 0f
            glowAnimator = null
            return
        }
        glowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = DesignTokens.Component.GlowFadeMs
            val incomingFrom = incoming.alpha
            val outgoingFrom = outgoing.alpha
            addUpdateListener { animator ->
                val f = animator.animatedValue as Float
                incoming.alpha = incomingFrom + (1f - incomingFrom) * f
                outgoing.alpha = outgoingFrom * (1f - f)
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
     * Live traffic graph. Restored first-place plot behavior
     * (user order, 2026-12-13): a static viewport, newest
     * sample at the right edge, redrawn once per sample. No
     * continuous scrolling, no frame loop, nothing jumping
     * or ticking between samples. Only the soft curves stay:
     * 1-2-1 smoothing and Catmull-Rom cubic beziers, no sharp
     * edges, gradient fill, download green and upload sky.
     * Samples come from the Engine ring, held across
     * background and reopen.
     */
    private inner class TrafficGraphView(
        private val downColor: Int,
        private val upColor: Int,
        private val peakColor: Int,
        private val gridColor: Int,
    ) : View(this@MainActivity) {
        private val windowSeconds = 59f
        private var down = FloatArray(0)
        private var up = FloatArray(0)
        private var shownPeak = 1f
        private var targetPeak = 1f
        private val smoothScratch = FloatArray(64)
        private val linePath = Path()
        private val fillPath = Path()

        private fun strokePaint(color: Int, widthDp: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = dp(widthDp).toFloat()
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            setShadowLayer(
                dp(AdaptivePolicy.shadowRadiusDp(5, densityDpi)).toFloat(), 0f, 0f,
                Color.argb(
                    AdaptivePolicy.shadowAlpha(if (darkMode) 140 else 60, densityDpi),
                    Color.red(color), Color.green(color), Color.blue(color),
                ),
            )
        }
        private val downPaint = strokePaint(downColor, 2)
        private val upPaint = strokePaint(upColor, 2)
        private val downFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val upFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val gridPaint = Paint().apply {
            color = gridColor
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
            alpha = 70
        }
        private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        // Peak value only, value and unit, glowing in the theme
        // tertiary (user orders 2026-12-13 and 2026-12-14: the
        // peak takes the set theme's colors like the counters).
        // Nothing else.
        private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = peakColor
            typeface = rajdhaniBold
            letterSpacing = if (L10n.language == L10n.ENGLISH) 0.04f else 0f
            setShadowLayer(
                dp(AdaptivePolicy.shadowRadiusDp(6, densityDpi)).toFloat(), 0f, 0f,
                Color.argb(
                    AdaptivePolicy.shadowAlpha(if (darkMode) 170 else 80, densityDpi),
                    Color.red(peakColor), Color.green(peakColor), Color.blue(peakColor),
                ),
            )
        }

        fun peakBps(): Long {
            var peak = 0f
            for (v in down) if (v > peak) peak = v
            for (v in up) if (v > peak) peak = v
            return peak.toLong()
        }

        fun setSamples(downValues: LongArray, upValues: LongArray, animate: Boolean) {
            fun fill(reuse: FloatArray, values: LongArray): FloatArray {
                val out = if (reuse.size == values.size) reuse else FloatArray(values.size)
                for (i in values.indices) out[i] = values[i].toFloat()
                return out
            }
            down = fill(down, downValues)
            up = fill(up, upValues)
            var peak = 1f
            for (v in down) if (v > peak) peak = v
            for (v in up) if (v > peak) peak = v
            targetPeak = peak
            shownPeak = targetPeak
            invalidate()
        }

        fun clear() {
            down = FloatArray(0)
            up = FloatArray(0)
            shownPeak = 1f
            targetPeak = 1f
            invalidate()
        }

        private fun pointY(value: Float, h: Float, peak: Float): Float {
            val topPad = h * 0.08f
            return (h - topPad - (value / peak) * h * 0.84f)
                .coerceIn(topPad * 0.4f, h - 1f)
        }

        private fun fillShader(color: Int, h: Float, topAlpha: Int): android.graphics.LinearGradient =
            android.graphics.LinearGradient(
                0f, 0f, 0f, h,
                Color.argb(topAlpha, Color.red(color), Color.green(color), Color.blue(color)),
                Color.argb(0, Color.red(color), Color.green(color), Color.blue(color)),
                android.graphics.Shader.TileMode.CLAMP,
            )

        /**
         * One series on the static axis: sample i sits
         * (n-1-i) seconds left of the right edge, newest at
         * the edge.
         */
        private fun drawSeries(
            canvas: Canvas, values: FloatArray, color: Int,
            stroke: Paint, fill: Paint, fillAlpha: Int,
            w: Float, h: Float, peak: Float,
        ): Float {
            val n = values.size
            if (n == 0) return h - 1f
            val smooth = smoothScratch
            for (i in 0 until n) {
                val prev = values[(i - 1).coerceAtLeast(0)]
                val next = values[(i + 1).coerceAtMost(n - 1)]
                smooth[i] = (prev + 2f * values[i] + next) / 4f
            }
            val pxPerSecond = w / windowSeconds
            fun xOf(i: Int): Float = w - (n - 1 - i) * pxPerSecond
            linePath.reset()
            if (n == 1) {
                // One sample is one second at the right edge,
                // never a full-width line claiming a minute
                // of history that does not stand.
                linePath.moveTo(
                    w - pxPerSecond, pointY(smooth[0], h, peak),
                )
                linePath.lineTo(w, pointY(smooth[0], h, peak))
            } else {
                linePath.moveTo(xOf(0), pointY(smooth[0], h, peak))
                for (i in 0 until n - 1) {
                    val p0 = smooth[(i - 1).coerceAtLeast(0)]
                    val p1 = smooth[i]
                    val p2 = smooth[i + 1]
                    val p3 = smooth[(i + 2).coerceAtMost(n - 1)]
                    val x1 = xOf(i)
                    val x2 = xOf(i + 1)
                    val dx = (x2 - x1) / 6f
                    val c1y = pointY(p1 + (p2 - p0) / 6f, h, peak)
                    val c2y = pointY(p2 - (p3 - p1) / 6f, h, peak)
                    linePath.cubicTo(x1 + dx, c1y, x2 - dx, c2y, x2, pointY(p2, h, peak))
                }
            }
            fillPath.reset()
            fillPath.addPath(linePath)
            fillPath.lineTo(w, h)
            // Fill spans the data alone: closing to the left
            // edge painted area under seconds with no sample
            // whenever the ring held less than a minute.
            fillPath.lineTo(
                if (n == 1) w - pxPerSecond else xOf(0), h,
            )
            fillPath.close()
            fill.shader = fillShader(color, h, fillAlpha)
            canvas.drawPath(fillPath, fill)
            canvas.drawPath(linePath, stroke)
            return pointY(smooth[n - 1].coerceAtLeast(0f), h, peak)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            // Quiet grid: baseline and two hairlines.
            gridPaint.alpha = 110
            canvas.drawLine(0f, h - 1f, w, h - 1f, gridPaint)
            gridPaint.alpha = 45
            canvas.drawLine(0f, h * 0.55f, w, h * 0.55f, gridPaint)
            canvas.drawLine(0f, h * 0.15f, w, h * 0.15f, gridPaint)
            if (down.isEmpty()) return
            val peak = shownPeak.coerceAtLeast(1f)
            canvas.save()
            canvas.clipRect(0f, 0f, w, h)
            drawSeries(canvas, up, upColor, upPaint, upFillPaint, if (darkMode) 70 else 45, w, h, peak)
            val headY = drawSeries(
                canvas, down, downColor, downPaint, downFillPaint,
                if (darkMode) 110 else 70, w, h, peak,
            )
            canvas.restore()
            // Glowing live head dot at the right edge.
            headPaint.color = Color.argb(
                if (darkMode) 70 else 45,
                Color.red(downColor), Color.green(downColor), Color.blue(downColor),
            )
            canvas.drawCircle(w - dp(3).toFloat(), headY, dp(7).toFloat(), headPaint)
            headPaint.color = downColor
            canvas.drawCircle(w - dp(3).toFloat(), headY, dp(3).toFloat(), headPaint)
            // Peak value at the plot's top start corner, sized
            // and placed as fractions of the plot itself.
            val (peakValue, peakUnit) = formatRate(peakBps())
            val peakText = L10n.counter("$peakValue $peakUnit")
            peakPaint.textSize = h * 0.14f
            val peakWidth = peakPaint.measureText(peakText)
            val peakX = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                w - w * 0.015f - peakWidth
            } else {
                w * 0.015f
            }
            // Same place as before: just above the plot's
            // utmost line, at its start.
            canvas.drawText(peakText, peakX, h * 0.15f - h * 0.02f, peakPaint)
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
        // Background cache: setValue and setProgress run on the
        // refresh cadence and on every gauge animation frame, and
        // rebuilding three GradientDrawables each time was the
        // churn. A background is rebuilt only when its mode or
        // colors actually change.
        private var gradientApplied = false
        private var progressColor: Int = Int.MIN_VALUE
        private var progressTrackColor: Int = Int.MIN_VALUE
        private var markerAppliedColor: Int = Int.MIN_VALUE
        private var gradientRtl: Boolean? = null
        private val clipRect = android.graphics.Rect()
        // App language decides, never the phone locale:
        // the bar mirrors in Persian alone.
        private val barRtl: Boolean
            get() = L10n.isFa

        init {
            val h = dp(DesignTokens.Component.BarHeightDp)
            // The marker is taller than the bar: the root never
            // clips it, and the bar centers in the marker's height.
            root.clipChildren = false
            root.clipToPadding = false
            root.minimumHeight = dp(DesignTokens.Component.BarMarkerDp)
            applyGradient()
            root.addView(
                track,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, h)
                    .apply { gravity = Gravity.CENTER_VERTICAL },
            )
            fillClip.addView(fillView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, h))
            root.addView(
                fillClip,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, h,
                ).apply { gravity = Gravity.CENTER_VERTICAL },
            )
            root.addView(
                marker,
                FrameLayout.LayoutParams(
                    dp(DesignTokens.Component.BarMarkerDp),
                    dp(DesignTokens.Component.BarMarkerDp),
                ).apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START },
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
            if (gradientApplied || color != progressColor || trackColor != progressTrackColor) {
                gradientApplied = false
                gradientRtl = null
                progressColor = color
                progressTrackColor = trackColor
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
            }
            this.fraction = fraction.coerceIn(0f, 1f)
            this.markerColor = color
            applyFraction()
        }

        private fun applyGradient() {
            if (gradientApplied && gradientRtl == barRtl) return
            gradientApplied = true
            gradientRtl = barRtl
            val orientation = if (barRtl) {
                GradientDrawable.Orientation.RIGHT_LEFT
            } else {
                GradientDrawable.Orientation.LEFT_RIGHT
            }
            progressColor = Int.MIN_VALUE
            progressTrackColor = Int.MIN_VALUE
            track.background = GradientDrawable(orientation, colors).apply {
                cornerRadius = dp(5).toFloat()
            }
            // A 22% gradient track vanished on light
            // cards; the unfilled scale must still read.
            track.alpha = if (darkMode) 0.22f else 0.40f
            fillView.background = GradientDrawable(orientation, colors).apply {
                cornerRadius = dp(5).toFloat()
            }
            fillClip.elevation = 0f
            marker.elevation = 0f
        }

        private fun applyFraction() {
            val w = root.width
            if (w <= 0) return
            val h = dp(DesignTokens.Component.BarHeightDp)
            // Clip bounds and translation, never layout params:
            // the gauge animator paints per frame and a layout
            // pass per frame is the cost this bar must not pay.
            // The fill keeps the bar's full width inside the clip,
            // so the gradient is clipped at the value, not
            // stretched. Fill runs from the reading start: left in
            // LTR, right in RTL, marker riding the same edge.
            val clipWidth = (w * fraction).toInt()
            if (barRtl) {
                clipRect.set(w - clipWidth, 0, w, h)
            } else {
                clipRect.set(0, 0, clipWidth, h)
            }
            fillClip.clipBounds = clipRect
            if (markerColor != markerAppliedColor) {
                markerAppliedColor = markerColor
                marker.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(markerColor)
                    setStroke(dp(2), palette.surfaceContainer)
                }
            }
            val markerSize = dp(DesignTokens.Component.BarMarkerDp)
            val start = ((w * fraction).toInt() - markerSize / 2)
                .coerceIn(0, (w - markerSize).coerceAtLeast(0))
            marker.translationX = if (barRtl) -start.toFloat() else start.toFloat()
        }
    }

    // -------------------------------------------------------------- refresh

    /**
     * The apparent state: the last power press paints the whole
     * screen at once, key, status, traffic and rings, while
     * teardown or startup runs behind it (user order
     * 2026-12-16). The paint stands until the engine truth
     * lands in the session the press claimed, or a newer
     * power claim from another surface supersedes it. No
     * timer hands paint back: a slow teardown never resurrects
     * a connected screen over a disconnect press, and a slow
     * startup never resurrects off over a connect press.
     */
    private fun apparentPhase(): Engine.Phase {
        val phase = Engine.phase
        val optimistic = optimisticPhase
        if (optimistic == null) {
            // Another surface pressed: tile, notification or
            // system. The screen follows the standing intent
            // the same way, apparent off over a teardown,
            // apparent connecting over a pending start. A
            // failure with the intent still connected is
            // truth and stands.
            return when {
                !Engine.powerDesiredActive &&
                    phase != Engine.Phase.OFF -> Engine.Phase.OFF
                Engine.powerDesiredActive &&
                    phase == Engine.Phase.OFF -> Engine.Phase.ENTRY
                else -> phase
            }
        }
        if (Engine.powerIntentGeneration() != optimisticPowerGen) {
            optimisticPhase = null
            optimisticFrom = null
            return phase
        }
        val newSession = Engine.sessionGeneration() != optimisticEngineGen
        val caughtUp = when (optimistic) {
            Engine.Phase.OFF ->
                phase == Engine.Phase.OFF || phase == Engine.Phase.FAILED
            else -> newSession && phase != Engine.Phase.OFF
        }
        if (caughtUp) {
            optimisticPhase = null
            optimisticFrom = null
            return phase
        }
        return optimistic
    }

    /**
     * Stack minimum height by phase: the fit budget plus
     * end padding while the status and traffic cards
     * stand, so overflow past the window is real scroll
     * range; zero while disconnected, where only header,
     * key, country and footer stand and fill-viewport
     * gives the key the whole freed height with the
     * country card and footer on screen, never below
     * the fold behind a budget for collapsed cards.
     */
    private fun applyMainMinimums(disconnected: Boolean) {
        val banner = !notificationsGranted() && !notifNoteDismissed
        if (mainTwoColumn) {
            mainRightColumn?.minimumHeight = if (disconnected) {
                0
            } else {
                layoutDp(
                    mainFit.contentBudgetDp(true, banner) -
                        maxOf(mainFit.headerDp, 52) - mainFit.gapDp,
                ) + mainEndPadPx
            }
        } else {
            mainStackRoot?.minimumHeight = if (disconnected) {
                0
            } else {
                layoutDp(mainFit.contentBudgetDp(false, banner)) +
                    mainEndPadPx
            }
        }
    }

    private fun refresh() {
        // One snapshot for the whole paint: engine threads
        // move phase, exit identity, ping and score under
        // this refresh, and reading each field at its paint
        // site tore the screen (new country over the old
        // IP, a held label over a live gauge). Every branch
        // below paints from these locals, and the guard at
        // the end repaints at once if the session moved
        // while painting, instead of waiting a ticker beat
        // with a half-old screen standing.
        val refreshSessionGen = Engine.sessionGeneration()
        val phase = Engine.phase
        val displayPhase = apparentPhase()
        val exitIpSnapshot = Engine.exitIp
        val exitCountrySnapshot = Engine.exitCountry
        val pingSnapshot = Engine.pingMs
        val statusLineSnapshot = Engine.statusLine
        val displayStatusSnapshot = Engine.displayStatus
        val blockingHoldSnapshot = Engine.blockingHold
        val selectedCodeSnapshot = Engine.selectedCountryCode
        // Windscribe copy: handleConnectionHapticFeedback drops the
        // first state and AppConnectButton plays LongPress when the
        // state lands on Connected or Disconnected. Named adaptation:
        // WayOut phases CONNECTED and OFF are those two states. The
        // landing plays Windscribe's exact LONG_PRESS; the earlier
        // CONFIRM adaptation read as only a faint tick on device
        // (user report, 2026-12-16).
        val previousHapticPhase = lastHapticPhase
        // A disconnect landing right behind the tap that
        // asked for it is the same gesture: the tap
        // already buzzed, a second landing buzz read as
        // a double. A connected landing, seconds later,
        // keeps its own.
        val quickOffLanding = phase == Engine.Phase.OFF &&
            android.os.SystemClock.elapsedRealtime() - lastHeroTapMs < 1500L
        if (activityStarted &&
            previousHapticPhase != null && phase != previousHapticPhase &&
            (phase == Engine.Phase.CONNECTED || phase == Engine.Phase.OFF) &&
            !quickOffLanding &&
            ::heroKey.isInitialized
        ) {
            heroKey.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        lastHapticPhase = phase
        val connected = displayPhase == Engine.Phase.CONNECTED
        val connecting = displayPhase == Engine.Phase.ENTRY || displayPhase == Engine.Phase.LIST ||
            displayPhase == Engine.Phase.TESTING || displayPhase == Engine.Phase.PROVING
        val failed = displayPhase == Engine.Phase.FAILED
        // Original disconnected layout (user order
        // 2026-12-25): while Off only header, key, country
        // card and footer stand. The status row, status card
        // and traffic card collapse whole, and in portrait
        // the key section takes all freed weight so the
        // button fills at proper size instead of sitting
        // small over an empty middle; in two columns the
        // right column bottom-aligns country and footer.
        // Connecting, connected and failed restore the
        // cards and the standing weights. Apparent
        // connecting over the old session still tearing
        // down reads plain Connecting, never the old line.
        val disconnected = displayPhase == Engine.Phase.OFF
        applyMainMinimums(disconnected)
        if (::statusCard.isInitialized) {
            setVisibilityIfChanged(
                statusCard,
                if (disconnected) View.GONE else View.VISIBLE,
            )
        }
        if (!mainTwoColumn && ::mainKeySection.isInitialized) {
            val keyParams =
                mainKeySection.layoutParams as? LinearLayout.LayoutParams
            val wantedWeight = if (disconnected) 5.7f else 2.6f
            if (keyParams != null && keyParams.weight != wantedWeight) {
                keyParams.weight = wantedWeight
                mainKeySection.layoutParams = keyParams
            }
        }
        mainRightColumn?.gravity =
            if (disconnected) Gravity.BOTTOM else Gravity.TOP
        setTextIfChanged(
            statusView,
            if (optimisticPhase == Engine.Phase.ENTRY &&
                Engine.sessionGeneration() == optimisticEngineGen
            ) {
                "Connecting"
            } else {
                displayStatusSnapshot
            },
        )
        setVisibilityIfChanged(
            statusRow,
            if (disconnected) View.GONE else View.VISIBLE,
        )
        statusRow.importantForAccessibility =
            if (displayPhase == Engine.Phase.OFF) {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            }
        // The traffic widget stands while connecting,
        // connected, reconnecting and failed; disconnected
        // it collapses with the status card, leaving only
        // the country card under the key. Connected it
        // carries the live samples; other standing phases
        // read zero with a cleared graph, never stale
        // totals. Sampling stops with the service stats
        // thread on disconnect; here a fresh sample
        // sequence adds exactly one point.
        if (::trafficCard.isInitialized) {
            setVisibilityIfChanged(
                trafficCard,
                if (disconnected) View.GONE else View.VISIBLE,
            )
            if (connected) {
                // A new session zeroes the counters until its
                // own first sample lands: the old session's
                // totals must never stand over it, and an
                // empty published rate is zero, not keep.
                val freshSession =
                    trafficSessionGen != refreshSessionGen
                trafficSessionGen = refreshSessionGen
                fun valueOnly(published: String): String =
                    if (published.isEmpty()) {
                        L10n.counter("0 B/s")
                    } else {
                        // One sign per line: the rectangle
                        // carries the arrow, the value is
                        // numbers only. Published strings wrap
                        // in an LTR isolate before the arrow,
                        // so strip isolate and arrow together.
                        L10n.counter(
                            published.trim(
                                '\u2066', '\u2069', '↓', '↑', ' ',
                            ),
                        )
                    }
                fun totalOnly(published: String): String =
                    if (published.isEmpty()) {
                        L10n.counter("0 B")
                    } else {
                        valueOnly(published)
                    }
                setRawTextIfChanged(
                    trafficDownView, valueOnly(Engine.trafficDownRate),
                )
                setRawTextIfChanged(
                    trafficUpView, valueOnly(Engine.trafficUpRate),
                )
                setRawTextIfChanged(
                    trafficTotalDownView,
                    totalOnly(Engine.trafficDownTotal),
                )
                setRawTextIfChanged(
                    trafficTotalUpView,
                    totalOnly(Engine.trafficUpTotal),
                )
                if (freshSession) {
                    trafficLastSeq = -1L
                    trafficGraph.clear()
                }
                // The ring lives on Engine, fed by the service, so
                // a reopened activity restores the whole minute
                // and only genuinely new samples animate in.
                val (snapDown, snapUp, seq) = Engine.trafficSnapshot()
                if (seq != trafficLastSeq) {
                    val restoring = trafficLastSeq == -1L
                    trafficLastSeq = seq
                    trafficGraph.setSamples(snapDown, snapUp, animate = !restoring)
                }
                // Localized by parts, never one interpolated
                // English sentence through the table: the
                // values are already localized counters.
                trafficGraph.contentDescription =
                    L10n.t("Traffic graph, last 60 seconds") + ". " +
                        L10n.t("Download") + " " +
                        trafficDownView.text + ", " +
                        L10n.t("Upload") + " " +
                        trafficUpView.text + "."
            } else {
                // Zero, never the last session's stale totals.
                trafficSessionGen = -1
                setRawTextIfChanged(trafficDownView, L10n.counter("0 B"))
                setRawTextIfChanged(trafficUpView, L10n.counter("0 B"))
                setRawTextIfChanged(
                    trafficTotalDownView, L10n.counter("0 B"),
                )
                setRawTextIfChanged(
                    trafficTotalUpView, L10n.counter("0 B"),
                )
                trafficGraph.contentDescription =
                    L10n.t("Traffic graph, last 60 seconds")
                if (trafficLastSeq != -1L) {
                    trafficLastSeq = -1L
                    trafficGraph.clear()
                }
            }
        }
        // The notification banner lives while connecting,
        // connected or held after a failure with the
        // permission denied (issue 2), below the status row:
        // the kill switch hold is exactly when the missing
        // persistent notification matters. Granted, dismissed
        // or Off all hide it. Off re-arms it, and so does a
        // moved power intent generation: a tile disconnect
        // and reconnect while this activity was stopped never
        // showed Off here, and the dismissal from the old
        // connection must not silence the new one.
        if (displayPhase == Engine.Phase.OFF ||
            (notifNoteDismissed &&
                Engine.powerIntentGeneration() !=
                notifDismissedPowerGen)
        ) {
            notifNoteDismissed = false
            preservedNotifDismissed = false
            notifDismissedPowerGen = -1
            preservedNotifDismissedPowerGen = -1
        }
        if (::notifNote.isInitialized) {
            val held = failed && Engine.blockingHold
            // No banner on the disconnected screen: only
            // header, key, country and footer stand there.
            // It returns while connecting, connected or
            // held after a failure, unless granted or
            // dismissed for this connection.
            setVisibilityIfChanged(
                notifNote,
                when {
                    notificationsGranted() || notifNoteDismissed ->
                        View.GONE
                    connecting || connected || held -> View.VISIBLE
                    else -> View.GONE
                },
            )
            notifNote.importantForAccessibility =
                if (notifNote.visibility == View.VISIBLE) {
                    View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                } else {
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                }
        }
        updateOpenHistorySheet()
        aboutUpdateSubtitle?.let { subtitle ->
            if (subtitle.isAttachedToWindow) {
                val text = if (updateChecking) {
                    "Checking..."
                } else {
                    updateStatus ?: "Check GitHub for a newer version"
                }
                if (subtitle.text?.toString() != L10n.t(text)) {
                    subtitle.text = L10n.t(text)
                }
            }
        }
        if (!updateDialogOpen &&
            OverlayKind.UPDATE in preservedOverlayStack
        ) {
            preservedUpdateInfo?.let { showUpdateDialog(it) }
        }
        // Session update work re-drives from the standing
        // refresh instead of trusting one timer: a pending
        // offer lands when the overlay over it closes, and
        // an armed retry re-schedules after recreation or a
        // check collision killed its timer. Both are cheap
        // flag reads while nothing stands, and neither runs
        // a check here: the offer only opens its dialogue
        // and the retry only sets its staggered timer.
        offerBlockingAnnouncement()
        offerPendingUpdate()
        scheduleUpdateRetryIfConnected()
        speedSheetSync?.invoke()
        cleannessSheetSync?.invoke()
        gamingSheetSync?.invoke()
        if (!Engine.gamingBackgroundPaused() &&
            Engine.phase == Engine.Phase.CONNECTED
        ) {
            maybeCheckAnnouncements()
        }
        updateRings(displayPhase = displayPhase)
        val heroPhase = displayPhase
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
                if (heroKey.contentDescription != L10n.t("Disconnect")) heroKey.contentDescription = L10n.t("Disconnect")
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.primary, palette.outlineVariant, HeroKeyView.RingMode.CONNECTED, animate = true,
                )
                setGlow(palette.primary, animate = true)
            }
            heroConnecting -> {
                // The key reads the action it now offers, instantly:
                // a connect press reads Disconnect while connecting.
                heroKey.setLabel("Disconnect")
                if (heroKey.contentDescription != L10n.t("Connecting. Tap to disconnect.")) heroKey.contentDescription = L10n.t("Connecting. Tap to disconnect.")
                // No narrow ring around the key while connecting
                // (user order, 2026-12-16): the dedicated gauge
                // carries the percent, and the key itself carries
                // the motion, orbiting arc segments in the theme
                // secondary over a breathing disc and glyph.
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.secondary, palette.outlineVariant, HeroKeyView.RingMode.CONNECTING, animate = true,
                )
                setGlow(palette.secondary, animate = true)
            }
            heroFailed -> {
                val heldLabel = if (blockingHoldSnapshot) "Disconnect" else "Connect"
                heroKey.setLabel(heldLabel)
                if (heroKey.contentDescription != L10n.t(heldLabel)) heroKey.contentDescription = L10n.t(heldLabel)
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.error, palette.outlineVariant, HeroKeyView.RingMode.STEADY, animate = true,
                )
                setGlow(palette.error, animate = true)
            }
            else -> {
                heroKey.setLabel("Connect")
                if (heroKey.contentDescription != L10n.t("Connect")) heroKey.contentDescription = L10n.t("Connect")
                heroKey.setVisual(
                    palette.primary, palette.primaryPressed, palette.onPrimary,
                    palette.outlineVariant, palette.outlineVariant, HeroKeyView.RingMode.HAIRLINE, animate = true,
                )
                setGlow(palette.outlineVariant, animate = true)
            }
        }
        // The status rectangle, one state at a time.
        if (!(connected && exitIpSnapshot.isNotEmpty())) {
            // Fixed slots: collapsing star and pin squeezed
            // the country line wider on every disconnect.
            setVisibilityIfChanged(starView, View.INVISIBLE)
            setVisibilityIfChanged(pinView, View.INVISIBLE)
        }
        when {
            connected && exitIpSnapshot.isNotEmpty() -> {
                setVisibilityIfChanged(starView, View.VISIBLE)
                setVisibilityIfChanged(pinView, View.VISIBLE)
                val starred = Engine.activeStarred(this)
                if (lastStarred != starred) {
                    lastStarred = starred
                    starView.alpha = if (starred) 1f else 0.45f
                    starView.setColorFilter(
                        if (starred) palette.primary else palette.onSurfaceVariant,
                    )
                    starView.contentDescription = L10n.t(
                        if (starred) "Saved exit. Tap to unsave." else "Save this exit"
                    )
                }
                val pinned = Engine.activePinned(this)
                if (lastPinned != pinned) {
                    lastPinned = pinned
                    pinView.alpha = if (pinned) 1f else 0.45f
                    pinView.setColorFilter(
                        if (pinned) palette.primary else palette.onSurfaceVariant,
                    )
                    pinView.contentDescription = L10n.t(
                        if (pinned) "Pinned exit. Tap to unpin." else "Pin this exit"
                    )
                }
                if (exitCountrySnapshot.isEmpty()) {
                    setTextIfChanged(
                        line1View, "Connected \u00b7 country unknown",
                    )
                } else {
                    setCountryFlagText(
                        line1View, exitCountrySnapshot,
                        Countries.nameOf(exitCountrySnapshot),
                    )
                }
                line1View.setTextColor(palette.onSurface)
                // Line 2's latency follows the heartbeat: Engine.pingMs
                // is written on every beat pass, and the number tweens
                // to each new measurement instead of snapping.
                setVisibilityIfChanged(liveDot, View.VISIBLE)
                val target = pingSnapshot
                if (target > 0 && target != pingTarget) {
                    pingNoReply = false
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
                                renderPingChip()
                            }
                            start()
                        }
                    }
                }
                setRawTextIfChanged(
                    line2View, composeLine2(exitIpSnapshot),
                )
                setVisibilityIfChanged(pingChip, View.VISIBLE)
                renderPingChip()
                renderGauge(exitIpSnapshot)
            }
            connected -> {
                // Connected with exit fields momentarily cleared
                // during a switch proof: shows the live status
                // and heartbeat latency rather than a bare
                // Connected over an empty line. Initial CONNECTED
                // itself waits for TUN plus proof (slice 3).
                setTextIfChanged(line1View, displayStatusSnapshot)
                line1View.setTextColor(palette.onSurface)
                setVisibilityIfChanged(
                    liveDot,
                    if (pingSnapshot > 0) View.VISIBLE else View.INVISIBLE,
                )
                setRawTextIfChanged(line2View, "")
                if (pingSnapshot > 0 && pingTarget < 0) {
                    pingTarget = pingSnapshot
                    pingShown = pingSnapshot
                }
                setVisibilityIfChanged(pingChip, View.VISIBLE)
                renderPingChip()
                renderGauge(exitIpSnapshot)
            }
            connecting -> {
                stopPingTween()
                setVisibilityIfChanged(liveDot, View.INVISIBLE)
                setVisibilityIfChanged(pingChip, View.INVISIBLE)
                val selected = Countries.of(selectedCodeSnapshot)
                when {
                    selectedCodeSnapshot == Engine.WARP_CODE ->
                        setTextIfChanged(line1View, "WARP only")
                    selectedCodeSnapshot == Engine.SAVED_CODE ->
                        setRawTextIfChanged(
                            line1View, savedSelectionLabel(),
                        )
                    selected != null -> setCountryFlagText(
                        line1View, selected.code, selected.name,
                    )
                    selectedCodeSnapshot.isNullOrEmpty() ->
                        setTextIfChanged(line1View, "Automatic")
                    subscriptionLabel() != null -> {
                        val label = iranFlagSpanned(line1View, subscriptionLabel()!!)
                        if (line1View.text?.toString() != label.toString()) {
                            line1View.text = label
                        }
                    }
                    // A saved code the list no longer offers is shown
                    // as itself, never dressed up as Automatic.
                    else -> setRawTextIfChanged(
                        line1View, selectedCodeSnapshot!!,
                    )
                }
                line1View.setTextColor(palette.onSurface)
                renderConnectGauge()
            }
            failed -> {
                stopPingTween()
                setVisibilityIfChanged(liveDot, View.INVISIBLE)
                setVisibilityIfChanged(pingChip, View.INVISIBLE)
                if (blockingHoldSnapshot) {
                    setTextIfChanged(line1View, "Traffic blocked")
                    setTextIfChanged(line2View, statusLineSnapshot)
                } else {
                    setTextIfChanged(line1View, statusLineSnapshot)
                    setTextIfChanged(line2View, "")
                }
                line1View.setTextColor(palette.error)
                dimGauge()
            }
            else -> {
                stopPingTween()
                setVisibilityIfChanged(liveDot, View.INVISIBLE)
                setVisibilityIfChanged(pingChip, View.INVISIBLE)
                setTextIfChanged(line1View, "Not connected")
                line1View.setTextColor(palette.onSurfaceVariant)
                setTextIfChanged(line2View, "")
                dimGauge()
            }
        }
        // Next exit pill: live while connected, Retry while
        // the kill switch holds traffic.
        if (::nextExitButton.isInitialized) {
            val held = blockingHoldSnapshot && failed
            nextExitButton.isEnabled = connected || held
            nextExitButton.alpha = if (connected || held) 1f else 0.45f
            val pillLabel = if (held) "Retry" else "Next exit"
            if (nextExitButton.text?.toString() != L10n.t(pillLabel)) {
                nextExitButton.text = L10n.t(pillLabel)
            }
            nextExitButton.contentDescription = L10n.t(
                if (held) "Retry" else "Next exit. Switch to another checked exit.",
            )
        }
        // Country card. The flag wash follows the country
        // the card names: a specific selection previews its
        // flag, Automatic, WARP only and the pools show the
        // proven exit while connected, and no country means
        // the plain card. WARP only names no country, so it
        // rides the Automatic road here exactly: plain
        // before proof, the proven exit's flag after it.
        // When the wash stands for the named
        // country the flag emoji leaves the value, so the
        // flag never appears twice.
        val selected = Countries.of(selectedCodeSnapshot)
        val washCode = FlagWashPolicy.displayCode(
            selectedCodeSnapshot,
            selected != null,
            connected,
            exitCountrySnapshot,
        )
        if (::flagWashView.isInitialized) flagWashView.show(washCode)
        when {
            selectedCodeSnapshot == Engine.WARP_CODE ->
                setTextIfChanged(countryValueView, "WARP only")
            selectedCodeSnapshot == Engine.SAVED_CODE ->
                setRawTextIfChanged(
                    countryValueView, savedSelectionLabel(),
                )
            selected != null && washCode == FlagWashPolicy.normalize(
                selectedCodeSnapshot,
            ) && flagWashView.isShowing(washCode) ->
                setRawTextIfChanged(countryValueView, selected.name)
            selected != null -> setCountryFlagText(
                countryValueView, selected.code, selected.name,
            )
            selectedCodeSnapshot.isNullOrEmpty() -> setTextIfChanged(
                countryValueView, "Automatic \u00b7 checked first",
            )
            subscriptionLabel() != null -> {
                val label = iranFlagSpanned(countryValueView, subscriptionLabel()!!)
                if (countryValueView.text?.toString() != label.toString()) {
                    countryValueView.text = label
                }
            }
            else -> setRawTextIfChanged(
                countryValueView, selectedCodeSnapshot!!,
            )
        }
        // Generation guard: the session moved while this
        // paint ran, so repaint once from the new truth
        // instead of leaving the torn half standing until
        // the next ticker beat.
        if (activityStarted && alive() &&
            (Engine.sessionGeneration() != refreshSessionGen ||
                Engine.phase != phase || Engine.exitIp != exitIpSnapshot)
        ) {
            handler.post { if (alive() && activityStarted) refresh() }
        }
    }

    private fun stopPingTween() {
        pingAnimator?.cancel()
        pingAnimator = null
        pingTarget = -1
        pingShown = -1
        pingNoReply = false
    }

    /** Line 2 while connected: the exit IP alone; the ping stands in its own chip. */
    private fun composeLine2(exitIp: String): String {
        // Persian: isolate the IP as one Latin unit so the
        // RTL paragraph keeps it at the start beside the
        // live dot instead of reversing blocks.
        return if (L10n.isFa) BidiPolicy.isolateLatinRuns(exitIp) else exitIp
    }

    /**
     * The ping chip's text, one state at a time: measuring
     * while a manual ping runs, no reply after a manual
     * silence, the tweened latency while one stands, and
     * the word Ping before any measurement. The latency is
     * one LTR isolate in Persian so number and unit never
     * reverse inside the chip.
     */
    private fun renderPingChip() {
        if (!::pingChip.isInitialized) return
        when {
            pingMeasuring ->
                setTextIfChanged(pingChip, "Measuring…")
            pingNoReply ->
                setTextIfChanged(pingChip, "No reply")
            pingShown > 0 -> setRawTextIfChanged(
                pingChip,
                if (L10n.isFa) {
                    "${BidiPolicy.LRI}$pingShown ms${BidiPolicy.PDI}"
                } else {
                    "$pingShown ms"
                },
            )
            else -> setTextIfChanged(pingChip, "Ping")
        }
        pingChip.contentDescription = L10n.t("Ping. Tap to measure.")
    }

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
        // Apparent connecting over the old session: the new
        // session has earned no percent yet, so the gauge
        // starts at zero and creeps the entry range while
        // teardown and the pending start run behind it. The
        // old session's 100 never stands over a fresh press.
        val apparentEntry = optimisticPhase == Engine.Phase.ENTRY &&
            Engine.sessionGeneration() == optimisticEngineGen
        val floor = if (apparentEntry) 0f else Engine.connectPercent.toFloat()
        val ceiling = when {
            apparentEntry -> 29f
            else -> when (Engine.phase) {
            Engine.Phase.ENTRY -> 29f
            Engine.Phase.LIST -> 44f
            Engine.Phase.TESTING -> 84f
            Engine.Phase.PROVING -> 99f
            else -> floor
            }
        }
        if (connectShown < floor) connectShown = floor
        val target = maxOf(floor, ceiling)
        if (target != connectTarget) {
            connectTarget = target
            connectAnimator?.cancel()
            val from = connectShown
            if (from >= target) {
                // Never backward: a lower ceiling after a phase
                // change holds the shown percent until the real
                // floor passes it. Snapping down read as the
                // connection losing ground it never lost.
                connectAnimator = null
            } else if (!ValueAnimator.areAnimatorsEnabled()) {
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
                        val value = animator.animatedValue as Float
                        // Paint at percent granularity, not every
                        // vsync of a creep that can run two
                        // minutes: at most 100 paints a connect.
                        if (value.toInt() != connectShown.toInt() ||
                            value >= target
                        ) {
                            connectShown = value
                            paintConnectGauge()
                        } else {
                            connectShown = value
                        }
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
        setTextIfChanged(line2View, "")
        line3Row.alpha = 1f
        setRawTextIfChanged(percentView, L10n.percent(percent))
        percentView.setTextColor(palette.primary)
        setTextIfChanged(levelView, "")
        gaugeBar.setProgress(connectShown / 100f, palette.primary, palette.surfaceContainerHigh)
    }

    private fun stopConnectGauge() {
        connectAnimator?.cancel()
        connectAnimator = null
        connectTarget = -1f
        connectShown = 0f
    }

    /** Line 3 while connected: the cleanness percent, its level word, and the bar. */
    private fun renderGauge(exitIp: String) {
        stopConnectGauge()
        // No IP, no score: a percent fetched for a previous
        // exit, or standing while the exit identity is
        // cleared mid-switch, clears instead of posing as
        // this exit's cleanness.
        val percent = if (exitIp.isNotEmpty() &&
            Engine.exitRisk?.ip == exitIp
        ) {
            Engine.cleanPercent
        } else {
            -1
        }
        line3Row.alpha = 1f
        if (percent >= 0) {
            setRawTextIfChanged(percentView, L10n.percent(percent))
            percentView.setTextColor(palette.onSurface)
            setTextIfChanged(levelView, when (Engine.cleanLevel) {
                "LOW" -> "Low risk"
                "MEDIUM" -> "Medium risk"
                "HIGH" -> "High risk"
                "VERY_HIGH" -> "Very high risk"
                else -> ""
            })
            gaugeBar.setValue(percent / 100f, Cleanness.scoreColor(100 - percent))
        } else {
            setTextIfChanged(percentView, "")
            percentView.setTextColor(palette.onSurfaceVariant)
            setTextIfChanged(levelView, "Not scored yet")
            gaugeBar.setValue(0f, palette.outlineVariant)
        }
    }

    /** Line 3 dormant: no numbers, the bar an empty dimmed track. */
    private fun dimGauge() {
        stopConnectGauge()
        line3Row.alpha = 0.45f
        setTextIfChanged(percentView, "")
        setTextIfChanged(levelView, "")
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
     * selection, a button): the sheet settles down in one
     * ViewDragHelper scroller run at the releasing finger's
     * velocity (base settle when there is no gesture), the scrim
     * fades with it, and the dialog is dismissed only when the
     * settle completes. There is
     * no instant-vanish path; the dialog is not cancelable by the
     * framework at all, so nothing can bypass the animation.
     *
     * Drag: the grab zone is the sheet's top 48dp (the M3 handle sits
     * in it). The sheet follows the finger 1:1 from the first pixel:
     * translation is set from the raw Y delta on every MOVE, with no
     * touch slop and no dead zone. Release past 25% of the sheet
     * height, or a downward flick, exits from the dragged position
     * continuing at the finger's tracked velocity; below the
     * threshold the sheet settles back the same way, one scroller
     * run, never a stop midway and a restart. With the system
     * animator scale at 0, sheets appear and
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
        // Modal sheets (the add-subscription popup, user order
        // 2026-12-17) close only by their own action button,
        // dragging the handle down, or the phone Back key: a
        // scrim tap and a handle tap do not dismiss them.
        private val modal: Boolean = false,
    ) {
        private val dialog: Dialog
        private val scrim: View
        val sheet: LinearLayout
        /**
         * Fires once when dismissal has finished and the dialog
         * window is gone. Duplicate guards clear here, never at
         * exit start, so no sheet can reopen over its own exit
         * animation and orphan the leaving window.
         */
        var onDismissed: (() -> Unit)? = null
        private val dismissCallbacks = ArrayList<() -> Unit>()
        private val dismissStartedCallbacks = ArrayList<() -> Unit>()
        private var dismissStartedFired = false
        private var finished = false

        /** Adds a finished-dismissal callback without replacing earlier ones. */
        fun addOnDismissed(callback: () -> Unit) {
            dismissCallbacks.add(callback)
        }

        /** Cleanup that must run the moment leaving begins: polls, runs, sync hooks. */
        fun addOnDismissStarted(callback: () -> Unit) {
            dismissStartedCallbacks.add(callback)
        }

        private fun noteDismissStarted() {
            if (dismissStartedFired) return
            dismissStartedFired = true
            for (callback in dismissStartedCallbacks.toList()) callback()
            dismissStartedCallbacks.clear()
        }

        /** True once dismissal has begun; late callbacks check it before touching the sheet. */
        val isDismissed: Boolean get() = dismissing

        // Fractions of the window, never the full display: display
        // metrics include system bars and the other half of a split
        // screen, so a 78% sheet overflowed the window it was in.
        // Landscape: the sheet opens stretched to the top, the
        // same space above it as the floating bottom margin plus
        // navigation inset below it (user order 2026-12-16). The
        // bottom inset is the main window's last seen value, the
        // same insets this dialog window receives, so the top
        // space is exact from the first frame. Dragging up still
        // docks fullscreen, reclaiming both margins.
        private val stretchToTop: Boolean = menuStretchLandscape
        private val sheetHeightPx: Int =
            if (stretchToTop) {
                // Top space clears the top inset too, not
                // only the bottom one mirrored: a landscape
                // status or cutout inset taller than the
                // navigation inset slid the handle under it.
                val topSpace = maxOf(
                    dp(8) + lastBarInsetsPx[3], dp(8) + lastBarInsetsPx[1],
                )
                (windowHeightPx() - topSpace)
                    .coerceAtLeast(dp(96))
            } else {
                (windowHeightPx() * heightFraction).toInt()
            }
        private val maxHeightPx: Int =
            (windowHeightPx() * growToFraction).toInt()
                .coerceAtLeast(sheetHeightPx)
        /** The sheet's live height: the opening height, or grown toward [maxHeightPx] by the handle. */
        private var currentHeightPx: Int = sheetHeightPx
        /** The card's bottom margin: the exit travel clears height plus margin. */
        private val bottomMarginPx: Int = 0
        private var insetBottomPx: Int = lastBarInsetsPx[3]
        /** Keyboard height while it stands over this sheet. */
        private var imeBottomPx: Int = 0
        /** System bar + cutout insets, left/top/right/bottom, for the fullscreen dock. */
        private var barInsetsPx = lastBarInsetsPx.copyOf()
        /**
         * True when this sheet may grow to the whole window
         * (user order, 2026-12-13: every bottom menu drags up
         * to completely fullscreen; the opening height is
         * unchanged). Docking morphs the floating chrome away
         * near the top: bottom and side margins, top corner
         * radius and elevation go to zero while the system
         * insets move inside as padding, so at maximum the
         * sheet is the screen, handle clear of the status bar.
         */
        private val fullscreenCapable: Boolean = growToFraction >= 0.999f
        /** Docking morph runs over the last stretch of growth travel. */
        private val dockStartFraction: Float = 0.82f
        private lateinit var sheetBackground: GradientDrawable
        private var cornerRadiusPx: Int = dp(DesignTokens.Radius.SheetTop)
        /** The caller's own sheet padding, captured before the dock adds insets to it. */
        private var basePaddingPx: IntArray? = null
        private val endPaddedScrolls = ArrayList<ScrollView>()
        private val endPaddedFooters = ArrayList<View>()
        /**
         * No bottom band (device report 2026-12-26): the
         * sheet stands on the bottom edge and its scroll
         * viewport runs to that edge, content scrolling
         * behind the transparent navigation pill. The
         * navigation inset rides inside the scroll as end
         * padding, so the last row rests clear of the pill
         * at maximum scroll instead of clipping above an
         * empty band of sheet padding, floating margin and
         * inset stacked under the viewport.
         */
        fun registerEndPaddedScroll(scroll: ScrollView) {
            scroll.clipToPadding = false
            if (scroll !in endPaddedScrolls) endPaddedScrolls.add(scroll)
            applyEndPadding()
        }
        /** Pinned footer rows clear the pill the same way, inside their own padding. */
        fun registerEndPaddedFooter(footer: View) {
            if (footer !in endPaddedFooters) endPaddedFooters.add(footer)
            applyEndPadding()
        }
        private fun applyEndPadding() {
            val end = dp(DesignTokens.Space.S2) + insetBottomPx
            for (scroll in endPaddedScrolls) {
                if (scroll.paddingBottom != end) {
                    scroll.setPadding(scroll.paddingLeft, scroll.paddingTop, scroll.paddingRight, end)
                }
            }
            for (footer in endPaddedFooters) {
                if (footer.paddingBottom != end) {
                    footer.setPadding(footer.paddingLeft, footer.paddingTop, footer.paddingRight, end)
                }
            }
        }
        /** Exit travel at the live height, so a grown sheet still clears the screen. */
        private val travelPx: Int
            get() = currentHeightPx + bottomMarginPx + insetBottomPx
        private var dismissing = false
        private var sheetAnimator: ValueAnimator? = null
        private var animGen = 0
        private var dragStartRawY = 0f
        private var dragStartRawX = 0f
        private var dragStartLiftPx = 0f
        private var velocityTracker: VelocityTracker? = null
        private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
        private var countedOpen = false
        // System fling limits, BottomSheetBehavior copy: the
        // behavior reads scaledMinimum/MaximumFlingVelocity from
        // ViewConfiguration and clamps the tracker to the maximum,
        // so release speed is the finger's, never a hardcoded one.
        private val viewConfiguration: ViewConfiguration =
            ViewConfiguration.get(this@MainActivity)
        val minFlingVelocity: Float =
            viewConfiguration.scaledMinimumFlingVelocity.toFloat()
        val maxFlingVelocity: Float =
            viewConfiguration.scaledMaximumFlingVelocity.toFloat()
        // The settle scroller, ViewDragHelper copy: release
        // settling runs on an OverScroller, the same machinery
        // BottomSheetBehavior settles with. Its curve is
        // chosen per settle by direction (decelerate landing,
        // accelerate leaving, emphasized to fullscreen), so
        // the scroller is rebuilt at each settle start.
        private var settleScroller = OverScroller(
            this@MainActivity,
            DesignTokens.Motion.emphasizedDecelerate(),
        )
        private var settleOnEnd: (() -> Unit)? = null
        /**
         * The sheet's exact lift: how far its top edge sits above
         * the opening rest, fractional. Positive is growth,
         * negative is pulled toward closing. Kept fractional so
         * sub-pixel drag deltas accumulate instead of rounding
         * away frame after frame, which read as the sheet
         * stopping under a slow finger.
         */
        private var liftPx: Float = -(sheetHeightPx + bottomMarginPx).toFloat()
        /**
         * Top-edge travel from the opening rest to maximum. A
         * fullscreen sheet's top reaches the window top, so the
         * travel is the window minus the floating bottom
         * margin and inset and the opening height; the height
         * itself still ends at the full window because the
         * margin is reclaimed as the sheet docks (applyLift).
         */
        private val maxLiftPx: Float
            get() = if (fullscreenCapable) {
                (windowHeightPx() - bottomMarginPx - insetBottomPx - sheetHeightPx)
                    .coerceAtLeast(0).toFloat()
            } else {
                (maxHeightPx - sheetHeightPx).toFloat()
            }
        /** Exit travel measured from the opening height, the lift a dismissal settles to. */
        private val dismissTravelPx: Int
            get() = sheetHeightPx + bottomMarginPx +
                maxOf(insetBottomPx, imeBottomPx)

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
                    if (!modal &&
                        event.actionMasked == MotionEvent.ACTION_DOWN
                    ) {
                        dismiss()
                    }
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
                // The sheet consumes its own touches. Without
                // this, a tap on non-clickable content such as
                // the title fell through the sheet to the scrim
                // behind it and dismissed the menu from inside
                // (add-subscription popup bug, user report
                // 2026-12-17).
                isClickable = true
                orientation = LinearLayout.VERTICAL
                val pad = DesignTokens.Component.SheetPaddingDp
                setPadding(dp(pad), 0, dp(pad), 0)
                // Edge to edge left and right (user order
                // 2026-12-12): no side margins, top corners rounded,
                // bottom corners square against the screen edges.
                // Inner padding above keeps row content readable.
                // Settings keeps its side padding: it is the
                // CenterPanelSession below, not this sheet.
                sheetBackground = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    val r = cornerRadiusPx.toFloat()
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                    setColor(palette.surfaceContainerLow)
                }
                background = sheetBackground
                elevation = dp(8).toFloat()
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        // Outline matches the background:
                        // top corners round, bottom square.
                        // A full round rect clipped the
                        // square bottom corners into
                        // transparent notches and shadowed
                        // a shape the sheet does not have.
                        val r = cornerRadiusPx
                        if (r <= 0) {
                            outline.setRect(0, 0, view.width, view.height)
                        } else {
                            val path = android.graphics.Path().apply {
                                moveTo(0f, view.height.toFloat())
                                lineTo(0f, r.toFloat())
                                quadTo(0f, 0f, r.toFloat(), 0f)
                                lineTo(
                                    (view.width - r).toFloat(), 0f,
                                )
                                quadTo(
                                    view.width.toFloat(), 0f,
                                    view.width.toFloat(), r.toFloat(),
                                )
                                lineTo(
                                    view.width.toFloat(),
                                    view.height.toFloat(),
                                )
                                close()
                            }
                            if (Build.VERSION.SDK_INT >= 30) {
                                outline.setPath(path)
                            } else {
                                @Suppress("DEPRECATION")
                                outline.setConvexPath(path)
                            }
                        }
                    }
                }
                clipToOutline = true
                // Parked below the window until show() animates it in.
                translationY = travelPx.toFloat()
            }
            root.addView(
                sheet,
                FrameLayout.LayoutParams(
                    // Edge to edge on a phone; capped and centered
                    // on a tablet instead of stretching full width.
                    minOf(windowWidthPx(), dp(DesignTokens.Component.MaxSheetWidthDp)),
                    sheetHeightPx,
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    // Centered in the whole window, clear of a
                    // side cutout: both side margins take the
                    // larger inset. Asymmetric margins center the
                    // sheet inside the remaining area instead,
                    // which stuck every menu to the right in
                    // landscape with the cutout on the left.
                    val sideMargin = maxOf(lastBarInsetsPx[0], lastBarInsetsPx[2])
                    leftMargin = sideMargin
                    rightMargin = sideMargin
                    bottomMargin = bottomMarginPx
                },
            )
            // The dialog window is edge to edge: the sheet floats
            // above the navigation bar and clear of a side cutout
            // instead of sliding under them in landscape.
            root.setOnApplyWindowInsetsListener { _, insets ->
                val bars = barInsets(insets)
                // The dialog decor can consume insets and
                // report bottom zero; never let that erase
                // the seeded navigation inset, or the sheet
                // footer slides under the pill (2026-12-25).
                barInsetsPx = intArrayOf(
                    maxOf(bars[0], lastBarInsetsPx[0]),
                    maxOf(bars[1], lastBarInsetsPx[1]),
                    maxOf(bars[2], lastBarInsetsPx[2]),
                    maxOf(bars[3], lastBarInsetsPx[3]),
                )
                insetBottomPx = barInsetsPx[3]
                imeBottomPx = imeBottom(insets)
                // Reapply at the live lift: a docked fullscreen
                // sheet keeps its zero margins and takes the
                // insets as inner padding instead.
                applyLift(liftPx)
                insets
            }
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
            // TalkBack path: the handle is a close control, not a
            // dead strip. A double tap dismisses; touch drags still
            // run through the touch listener above.
            dragZone.isClickable = true
            dragZone.isFocusable = true
            dragZone.contentDescription = L10n.t("Close sheet")
            // A modal sheet's handle closes by dragging down
            // only, never by tap (user order 2026-12-17).
            if (!modal) dragZone.setHapticClickListener { dismiss() }
            sheet.addView(
                dragZone,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    // The title sits just under the handle and
                    // the content runs all the way up (user
                    // order 2026-12-16). The old 72dp grab zone
                    // left an empty band behind the handle with
                    // the title and content pushed down, worst
                    // docked fullscreen where the status inset
                    // padding stacks on top of it. The handle
                    // strip stays full width and the nested
                    // scroll still drags the sheet from the
                    // content top.
                    dp(DesignTokens.Component.DragZoneDp),
                ),
            )
            dialog = Dialog(this@MainActivity)
            // Edge to edge before content: the root is the
            // whole window, scrim over header and footer
            // strips included (applyDialogEdgeToEdge).
            dialog.window?.let { applyDialogEdgeToEdge(it) }
            localeTextDirection(root)
            dialog.setContentView(root)
            // No platform window animation beside our
            // own: the Material dialog theme fades the
            // whole window in and out while the sheet
            // itself translates and the scrim fades, so
            // opening and closing showed the sheet twice
            // overlapping, once at rest fading and once
            // travelling (device video 2026-12-28). The
            // manual enter and exit own the motion alone.
            dialog.window?.setWindowAnimations(0)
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
                applyCutoutMode(this)
                // Resize, never pan: the insets road above moves
                // the menu over the keyboard with its title
                // standing, instead of the platform shoving the
                // whole window up and hiding the top.
                setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
                )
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
                applySystemBarAppearance(this)
            }
        }

        /** True when the dialog window actually opened. */
        fun show(): Boolean {
            if (!alive() || dialog.isShowing || dismissing || finished) {
                // A failed show must not wedge the caller's
                // duplicate guard or leave a poll running over a
                // sheet nobody can see: finish the dismissal
                // bookkeeping so every guard clears.
                if (!dialog.isShowing) {
                    dismissing = true
                    noteDismissStarted()
                    noteDismissed()
                }
                return false
            }
            if (runCatching { dialog.show() }.isFailure) {
                dismissing = true
                noteDismissStarted()
                noteDismissed()
                return false
            }
            liveSheets.add(this)
            sheet.rootView.requestApplyInsets()
            countedOpen = true
            openOverlayCount++
            if (!ValueAnimator.areAnimatorsEnabled()) {
                applyLift(0f)
                return true
            }
            animateSheet(
                0f,
                DesignTokens.Motion.SheetEnterMs,
                DesignTokens.Motion.emphasizedDecelerate(),
                onEnd = null,
            )
            return true
        }

        private fun noteDismissed() {
            if (finished) return
            finished = true
            if (countedOpen) {
                countedOpen = false
                openOverlayCount = (openOverlayCount - 1).coerceAtLeast(0)
            }
            liveSheets.remove(this)
            onDismissed?.invoke()
            for (callback in dismissCallbacks.toList()) callback()
            dismissCallbacks.clear()
        }

        /**
         * Instant exit for recreation and onDestroy, including
         * mid exit-animation: cancelling the animator and taking
         * the window down now is what keeps a leaving sheet from
         * leaking its window across recreation.
         */
        fun dismissNow() {
            if (finished) return
            dismissing = true
            cancelSettle()
            velocityTracker?.recycle()
            velocityTracker = null
            noteDismissStarted()
            runCatching { dialog.dismiss() }
            noteDismissed()
        }

        /** The one and only way a sheet leaves. Safe to call twice. */
        fun dismiss() = dismiss(0f)

        private fun dismiss(velocityY: Float) {
            if (dismissing || finished) return
            if (!dialog.isShowing) {
                dismissing = true
                noteDismissStarted()
                noteDismissed()
                return
            }
            dismissing = true
            noteDismissStarted()
            // The leaving window stops eating touches at
            // once (device report 2026-12-27: no button
            // answered for about a second after closing a
            // menu). The exit animation still runs its
            // full course over the app, but taps land on
            // the app under it from this frame, never on
            // the invisible full-screen scrim.
            dialog.window?.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            )
            if (!ValueAnimator.areAnimatorsEnabled()) {
                runCatching { dialog.dismiss() }
                noteDismissed()
                return
            }
            // One continuous settle from wherever the finger left
            // the sheet, at the finger's speed: no restart from
            // rest, no clamped duration breaking the velocity.
            settleToLift(
                -dismissTravelPx.toFloat(),
                velocityY,
                onEnd = {
                    runCatching { dialog.dismiss() }
                    noteDismissed()
                },
                leaving = true,
            )
        }

        /**
         * The spring back to rest after a short drag, continuing at
         * the finger's velocity the same way. Rest is a height as
         * well as a translation now: the opening height, or the
         * grown height when the drag carried the sheet nearer it.
         */
        private fun springBack(velocityY: Float, targetHeightPx: Int = sheetHeightPx) {
            // Maximum height maps to maxLift, not to the raw
            // height delta: a fullscreen sheet reclaims its
            // bottom margin on the way, so settling to the
            // height delta would overshoot into the clamp and
            // sit docked while the scroller finished unseen.
            val targetLiftPx = if (targetHeightPx >= maxHeightPx) {
                maxLiftPx
            } else {
                (targetHeightPx - sheetHeightPx).toFloat()
            }
            settleToLift(targetLiftPx, velocityY, null)
        }

        /**
         * Applies an exact lift: growth above rest, translation
         * below it, scrim in proportion. The top edge follows
         * the lift 1:1 in both directions. Near maximum a
         * fullscreen sheet docks: over the last stretch of
         * travel the floating bottom and side margins, the
         * top corner radius and the elevation morph to zero
         * on a smoothstep (no velocity kink at either end of
         * the morph), the reclaimed margin joins the height
         * so the top edge never leaves the finger, the width
         * cap opens to the whole window, and the system
         * insets move inside as padding. At maximum the sheet
         * is the screen; dragging back down undocks through
         * the same morph in reverse, one motion.
         */
        private fun applyLift(lift: Float) {
            // Clamp both ends: dragging past the exit travel
            // parked the sheet far below the window and the
            // release settle travelled the extra distance
            // unseen before the dismissal landed.
            liftPx = lift.coerceIn(
                -dismissTravelPx.toFloat(), maxLiftPx,
            )
            val dock = if (fullscreenCapable && maxLiftPx > 0f && liftPx > 0f) {
                val t = ((liftPx / maxLiftPx) - dockStartFraction) /
                    (1f - dockStartFraction)
                val clamped = t.coerceIn(0f, 1f)
                clamped * clamped * (3f - 2f * clamped)
            } else {
                0f
            }
            // The keyboard is a bottom inset like the navigation
            // bar: the sheet floats above whichever stands
            // taller, and its height shrinks to the room left
            // so the handle and title never leave the top of
            // the window when the keyboard rises in landscape.
            // Bottom edge, never floating over the pill:
            // only the keyboard lifts the sheet, the
            // navigation inset is end padding inside.
            val restBottomMarginPx = bottomMarginPx + imeBottomPx
            val bottomMargin = (restBottomMarginPx * (1f - dock)).roundToInt()
            val rawHeightPx = if (liftPx >= 0f) {
                sheetHeightPx + liftPx.roundToInt() +
                    (restBottomMarginPx * dock).roundToInt()
            } else {
                sheetHeightPx
            }
            // The height cap guards the keyboard case
            // only: with the keyboard standing, the top
            // must stay below the status bar. Without it,
            // capping at the rest top space pinned a
            // stretched landscape sheet in place for the
            // first stretch of every upward drag, the
            // top edge refusing the finger until docking.
            val topFloorPx = when {
                dock > 0f -> 0
                imeBottomPx > 0 -> barInsetsPx[1]
                else -> 0
            }
            val heightPx = minOf(
                rawHeightPx,
                (windowHeightPx() - topFloorPx - bottomMargin)
                    .coerceAtLeast(dp(96)),
            )
            sheet.translationY = if (liftPx >= 0f) 0f else -liftPx
            val params = sheet.layoutParams as FrameLayout.LayoutParams
            // Equal side margins, the larger inset on both
            // sides: asymmetric margins shift a centered sheet
            // toward the smaller inset (stuck right with a
            // left cutout). Docking still morphs both to zero
            // and the insets move inside as padding below.
            val sideMarginPx = maxOf(barInsetsPx[0], barInsetsPx[2])
            val leftMargin = (sideMarginPx * (1f - dock)).roundToInt()
            val rightMargin = leftMargin
            val availableWidth = (windowWidthPx() - leftMargin - rightMargin)
                .coerceAtLeast(1)
            val restWidthCap = dp(DesignTokens.Component.MaxSheetWidthDp)
            val widthCap = restWidthCap +
                ((windowWidthPx() - restWidthCap).coerceAtLeast(0) * dock).roundToInt()
            val widthPx = minOf(availableWidth, widthCap)
            if (heightPx != currentHeightPx || widthPx != params.width ||
                leftMargin != params.leftMargin || rightMargin != params.rightMargin ||
                bottomMargin != params.bottomMargin
            ) {
                currentHeightPx = heightPx
                params.width = widthPx
                params.height = heightPx
                params.leftMargin = leftMargin
                params.rightMargin = rightMargin
                params.bottomMargin = bottomMargin
                sheet.layoutParams = params
            }
            val radiusPx = (dp(DesignTokens.Radius.SheetTop) * (1f - dock)).roundToInt()
            if (radiusPx != cornerRadiusPx) {
                cornerRadiusPx = radiusPx
                val r = radiusPx.toFloat()
                sheetBackground.cornerRadii =
                    floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                sheet.invalidateOutline()
            }
            sheet.elevation = dp(8) * (1f - dock)
            val base = basePaddingPx ?: intArrayOf(
                sheet.paddingLeft, sheet.paddingTop,
                sheet.paddingRight, sheet.paddingBottom,
            ).also { basePaddingPx = it }
            val padLeft = base[0] + (barInsetsPx[0] * dock).roundToInt()
            val padTop = base[1] + (barInsetsPx[1] * dock).roundToInt()
            val padRight = base[2] + (barInsetsPx[2] * dock).roundToInt()
            val padBottom = base[3]
            if (padLeft != sheet.paddingLeft || padTop != sheet.paddingTop ||
                padRight != sheet.paddingRight || padBottom != sheet.paddingBottom
            ) {
                sheet.setPadding(padLeft, padTop, padRight, padBottom)
            }
            applyEndPadding()
            scrim.alpha = DesignTokens.ScrimAlpha *
                (1f - (sheet.translationY / dismissTravelPx).coerceIn(0f, 1f))
        }


        /** Stops any running settle or enter animation where it stands. */
        private fun cancelSettle() {
            animGen++
            settleScroller.abortAnimation()
            settleOnEnd = null
            sheetAnimator?.cancel()
            sheetAnimator = null
        }

        /**
         * Settles the lift to [targetLiftPx] in one OverScroller
         * run from the release position, driven frame by frame
         * with postOnAnimation the way BottomSheetBehavior's
         * SettleRunnable drives continueSettling. The base
         * duration is the M3 token for the destination:
         * fullscreen long1, leaving sheet-exit, landing back
         * at rest the drag-settle cap. Less remaining travel
         * or a faster release fling takes proportionally
         * less, so a dragged sheet continues at the finger's
         * speed. While the finger is down there is no settle
         * at all: the drag road applies the lift 1:1. The
         * sheet never stops midway and restarts.
         */
        private fun settleToLift(
            targetLiftPx: Float,
            velocityY: Float,
            onEnd: (() -> Unit)? = null,
            leaving: Boolean = false,
        ) {
            if (!ValueAnimator.areAnimatorsEnabled()) {
                applyLift(targetLiftPx)
                onEnd?.invoke()
                return
            }
            val deltaPx = (targetLiftPx - liftPx).roundToInt()
            if (deltaPx == 0) {
                applyLift(targetLiftPx)
                onEnd?.invoke()
                return
            }
            val gen = ++animGen
            sheetAnimator?.cancel()
            sheetAnimator = null
            settleOnEnd = onEnd
            // Proportional to the remaining travel against
            // the destination token, and a release fling
            // faster than that shortens it further, so the
            // sheet continues at the finger's speed after
            // release instead of resisting it over a short
            // remainder. The floor keeps a short settle
            // visible, never instant; the cap is the token
            // itself. In landscape the stretched sheet's
            // growth travel is only the margins, so this same
            // road settles that short travel quickly instead
            // of dragging it out at portrait duration.
            // OverScroller is the one road the OS animator
            // scale does not apply by itself, so osScaledMs
            // applies it exactly once here; every
            // ValueAnimator road is scaled by the OS and
            // must never be multiplied again.
            val referenceTravelPx = maxOf(
                dismissTravelPx.toFloat(),
                maxLiftPx,
                1f,
            )
            val distancePx = kotlin.math.abs(deltaPx).toFloat()
            // Fullscreen token only for a sheet that can
            // actually grow: with maxLift at zero, settling
            // back to rest met target >= max and took the
            // long fullscreen duration for a short landing.
            val growing = maxLiftPx > 0f && targetLiftPx >= maxLiftPx
            val baseMs = when {
                growing -> DesignTokens.Motion.FullscreenMs
                leaving -> DesignTokens.Motion.SheetExitMs
                else -> DesignTokens.Motion.SettleMaxMs
            }
            var durationMs = baseMs * distancePx / referenceTravelPx
            val releaseSpeed = kotlin.math.abs(velocityY)
            if (releaseSpeed > minFlingVelocity) {
                val flingMs = distancePx / releaseSpeed * 1000f
                if (flingMs < durationMs) durationMs = flingMs
            }
            val settleMs = osScaledMs(
                durationMs.toLong().coerceIn(
                    DesignTokens.Motion.SettleMinMs,
                    baseMs,
                ),
            ).coerceAtLeast(1L)
            settleScroller = OverScroller(
                this@MainActivity,
                when {
                    growing -> DesignTokens.Motion.emphasized()
                    leaving ->
                        DesignTokens.Motion.emphasizedAccelerate()
                    else -> DesignTokens.Motion.emphasizedDecelerate()
                },
            )
            settleScroller.startScroll(
                0,
                liftPx.roundToInt(),
                0,
                deltaPx,
                settleMs.toInt(),
            )
            sheet.postOnAnimation(object : Runnable {
                override fun run() {
                    if (gen != animGen) return
                    if (settleScroller.computeScrollOffset()) {
                        applyLift(settleScroller.currY.toFloat())
                        sheet.postOnAnimation(this)
                    } else {
                        applyLift(targetLiftPx)
                        val callback = settleOnEnd
                        settleOnEnd = null
                        callback?.invoke()
                    }
                }
            })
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
            onEnd: (() -> Unit)?,
        ) {
            val gen = ++animGen
            settleScroller.abortAnimation()
            settleOnEnd = null
            sheetAnimator?.cancel()
            val fromY = sheet.translationY
            sheetAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs
                this.interpolator = interpolator
                addUpdateListener { animator ->
                    val fraction = animator.animatedValue as Float
                    val y = fromY + (toY - fromY) * fraction
                    // Entrance only: the sheet rises at its
                    // opening height, which is lift below rest.
                    applyLift(-y)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (gen == animGen) onEnd?.invoke()
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        // A cancel that no newer animation replaced
                        // still completes the exit bookkeeping.
                        if (gen == animGen) onEnd?.invoke()
                    }
                })
                start()
            }
        }

        /**
         * A finger landing anywhere on the sheet content takes
         * the sheet over at once: any running enter or settle
         * animation stops where it stands, so the sheet never
         * keeps travelling against the touch while the drag
         * is still proving itself past touch slop.
         */
        fun grabForTouch() {
            if (!dismissing) cancelSettle()
        }

        /**
         * A touch that never became a sheet drag ends here:
         * if the grab froze the sheet away from a rest height,
         * it settles to the nearer rest at the standard speed.
         * A tap never dismisses through this road.
         */
        fun resumeAfterTouch() {
            if (dismissing || finished) return
            val nearerMax = liftPx > maxLiftPx / 2f
            springBack(0f, if (nearerMax) maxHeightPx else sheetHeightPx)
        }

        /** Ends a drag without closing: cancel and extra fingers land here. */
        fun cancelDrag() {
            velocityTracker?.recycle()
            velocityTracker = null
            activePointerId = MotionEvent.INVALID_POINTER_ID
            if (dismissing) return
            val nearerMax = liftPx > maxLiftPx / 2f
            springBack(0f, if (nearerMax) maxHeightPx else sheetHeightPx)
        }

        /**
         * Feeds the tracker raw screen coordinates, never the
         * event's view-local ones. BottomSheetBehavior's tracker
         * receives events in the parent's coordinates and the
         * parent does not move; here the drag zone and the
         * scroll view ride the sheet itself, so view-local y
         * barely changes while the finger sweeps: the sheet
         * follows the finger and cancels the measured velocity,
         * which read as a near-zero or upward release velocity
         * and sprang the sheet back open (the #99 resisting
         * close). Raw coordinates measure the finger alone.
         */
        fun addRawMovement(tracker: VelocityTracker, event: MotionEvent) {
            val raw = MotionEvent.obtain(event)
            raw.setLocation(event.rawX, event.rawY)
            tracker.addMovement(raw)
            raw.recycle()
        }

        private fun onDragTouch(event: MotionEvent): Boolean {
            // A sheet on its way out takes no new drags.
            if (dismissing) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // Grabbing mid-animation (a rise, a spring-back)
                    // takes over from the current position, seamlessly.
                    cancelSettle()
                    activePointerId = event.getPointerId(0)
                    dragStartRawY = event.rawY
                    dragStartRawX = event.rawX
                    dragStartLiftPx = liftPx
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().also { addRawMovement(it, event) }
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // Switch to the new finger without a jump: the
                    // drag origin moves by exactly the offset
                    // between the fingers, so lift is unchanged.
                    val newIndex = event.actionIndex
                    val oldIndex = event.findPointerIndex(activePointerId)
                    if (oldIndex >= 0) {
                        dragStartRawY += event.getRawY(newIndex) -
                            event.getRawY(oldIndex)
                    } else {
                        dragStartRawY = event.getRawY(newIndex)
                        dragStartLiftPx = liftPx
                    }
                    activePointerId = event.getPointerId(newIndex)
                    velocityTracker?.clear()
                    velocityTracker?.let { addRawMovement(it, event) }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) ==
                        activePointerId && event.pointerCount > 1
                    ) {
                        val newIndex = if (event.actionIndex == 0) 1 else 0
                        dragStartRawY += event.getRawY(newIndex) -
                            event.getRawY(event.actionIndex)
                        activePointerId = event.getPointerId(newIndex)
                        velocityTracker?.clear()
                        velocityTracker?.let { addRawMovement(it, event) }
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (activePointerId == MotionEvent.INVALID_POINTER_ID) return true
                    velocityTracker?.let { addRawMovement(it, event) }
                    // 1:1 from the first pixel, no slop, no dead
                    // zone, both directions on one lift value: how
                    // far the top edge sits above the opening rest.
                    // Positive lift is growth (height toward the
                    // grown fraction, translation at rest); negative
                    // lift is the old downward drag (opening height,
                    // translation following the finger). Dragging a
                    // grown sheet down therefore shrinks it first,
                    // then pulls it toward closing, one motion.
                    val pointerIndex = event.findPointerIndex(activePointerId)
                    if (pointerIndex < 0) return true
                    val lift = dragStartLiftPx -
                        (event.getRawY(pointerIndex) - dragStartRawY)
                    applyLift(lift)
                }
                MotionEvent.ACTION_UP -> {
                    if (event.getPointerId(event.actionIndex) != activePointerId) return true
                    var velocityY = 0f
                    velocityTracker?.let { tracker ->
                        addRawMovement(tracker, event)
                        tracker.computeCurrentVelocity(1000, maxFlingVelocity)
                        velocityY = tracker.yVelocity
                        tracker.recycle()
                    }
                    velocityTracker = null
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    // A tap on the handle dismisses a non-modal
                    // sheet: the touch listener consumes every
                    // event, so the click listener alone never
                    // fired for a finger. Movement inside touch
                    // slop and a short press is the tap; a real
                    // drag still settles below. Modal sheets
                    // keep their drag-only close.
                    val tapSlop = viewConfiguration.scaledTouchSlop
                    if (!modal &&
                        kotlin.math.abs(event.rawY - dragStartRawY) <= tapSlop &&
                        kotlin.math.abs(event.rawX - dragStartRawX) <= tapSlop &&
                        event.eventTime - event.downTime < 400L
                    ) {
                        sheet.playMainHaptic()
                        dismiss()
                        return true
                    }
                    // The release hands the exact lift position and the
                    // tracked velocity to the one exit / spring path:
                    // no reset of translation, no re-layout at lift.
                    settleRelease(velocityY)
                }
                MotionEvent.ACTION_CANCEL -> {
                    // A system cancel is not a flick: the sheet
                    // springs back, it never closes on a cancel.
                    cancelDrag()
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
         * A downward flick closes in one settle through the
         * default height, never stopping there midway; an
         * upward flick expands; a slow drag closes past the
         * founded quarter of the opening height, otherwise it
         * settles at the nearer rest height, continuing at the
         * finger velocity through springBack.
         */
        fun settleRelease(velocityY: Float) {
            if (dismissing) return
            // BottomSheetBehavior.shouldHide seam, named
            // adaptation: the source hides on a downward release
            // when skipCollapsed is set, with no projection at
            // all; without it, a sheet above the collapsed
            // offset never hides and below it must project past
            // half the peek height. This sheet has no collapsed
            // or peek state, open and closed are its states, so
            // the founded equivalent is the skipCollapsed
            // behavior: a downward flick hides. The #99
            // adaptation invented a peek-style projection
            // threshold measured from a state that does not
            // exist here, and ordinary intended flicks from the
            // grown height only retracted to default, again and
            // again, which is the resisting close on device.
            when {
                velocityY < -minFlingVelocity ->
                    springBack(velocityY, if (maxHeightPx > sheetHeightPx) maxHeightPx else sheetHeightPx)
                velocityY > minFlingVelocity -> dismiss(velocityY)
                sheet.translationY > sheetHeightPx * 0.25f -> dismiss(velocityY)
                liftPx > maxLiftPx / 2f ->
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
            if (dismissing) return false
            return if (up) {
                // Judged by lift, never by height against
                // maxHeightPx: a fullscreen sheet at maximum
                // lift stands window minus navigation inset
                // tall, so height never reached the window
                // height, every upward swipe was taken over
                // by hand, and release settled instead of
                // flinging (device report 2026-12-27).
                sheet.translationY > 0f || liftPx < maxLiftPx - 1f
            } else {
                // Downward at the content top always
                // belongs to the sheet, growing or not:
                // a non-growing modal sheet could only
                // close by its handle, never by sweeping
                // its own content down.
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
            if (dismissing) return 0
            cancelSettle()
            // One fractional lift for both directions: finger up
            // undoes translation then grows, finger down shrinks
            // then pulls toward close, 1:1 with no rounding loss.
            // Only upward travel past maximum is left over for
            // content scrolling; downward delta is all consumed.
            val targetLiftPx = liftPx + deltaPx
            applyLift(targetLiftPx)
            val leftover = targetLiftPx - maxLiftPx
            return if (leftover > 0f) leftover.roundToInt() else 0
        }

        /** True once the sheet sits at its maximum lift. */
        val nestedAtMax: Boolean get() = liftPx >= maxLiftPx - 1f

        /** Lift travel still open upward, for the fling bound. */
        val nestedUpTravelPx: Float
            get() = (maxLiftPx - liftPx).coerceAtLeast(0f)

        /** Lift travel still open downward to full exit. */
        val nestedDownTravelPx: Float
            get() = (liftPx + dismissTravelPx).coerceAtLeast(0f)

        /** True while the sheet stands between rest heights. */
        val nestedBetweenRests: Boolean
            get() = liftPx > 1f && liftPx < maxLiftPx - 1f ||
                liftPx < -1f
    }

    /**
     * The menus' scrolling content with BottomSheetBehavior
     * nested pre-scroll, copied logic as a named adaptation:
     * dispatch watches every touch, and once a drag passes
     * touch slop in a direction the sheet must consume first
     * (up while below maximum, down at content top), it
     * cancels the child, takes the gesture over, feeds deltas
     * to the sheet 1:1, and hands any upward leftover past
     * maximum to content scrolling in the same gesture. A
     * downward sweep that starts inside scrolled content
     * transfers mid-gesture the moment the content reaches
     * its top: only the distance swept past the top moves
     * the sheet, shrinking it first and then pulling it
     * toward close, never the whole drag since touch-down.
     * Release settles at the finger's velocity through the
     * session's ViewDragHelper settle; an upward flick already
     * at maximum flings the content.
     * Taps and content scrolling the sheet does not consume
     * pass through untouched, so rows stay clickable.
     */
    /**
     * Two-page tab pager for the Speed Test / Connections
     * tabs. Tab chips only (user order 2026-12-25: the
     * right-left swipe was buggy and unresponsive on device,
     * so the gesture is removed whole). The section
     * animation stays: tapping a chip slides pages on the
     * standard motion token, RTL mirrored. No touch
     * interception here at all, so vertical scrolling and
     * sheet drag belong entirely to the sheet ScrollView.
     */
    private inner class TabPagerLayout(
        private val pages: List<View>,
        private val onPageChanged: (Int) -> Unit,
    ) : FrameLayout(this@MainActivity) {
        var currentPage: Int = 0
            private set
        // Guards a cancelled slide's end action from hiding
        // the page a rapid second tap just brought back.
        private var transitionGeneration = 0

        init {
            pages.forEachIndexed { index, page ->
                page.visibility = if (index == 0) View.VISIBLE else View.GONE
                page.importantForAccessibility = if (index == 0) {
                    View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                } else {
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                }
                addView(page, LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
                ))
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // Height is the standing page alone. Measuring
            // the GONE page too made the pager as tall as the
            // taller tab, so the shorter tab stood over a
            // blank scroll of the other tab's height, and
            // every layout pass paid to measure a hidden
            // connections list nobody could see.
            val page = pages[currentPage]
            measureChild(page, widthMeasureSpec, heightMeasureSpec)
            setMeasuredDimension(
                resolveSize(suggestedMinimumWidth, widthMeasureSpec),
                resolveSize(page.measuredHeight, heightMeasureSpec),
            )
        }

        private fun markA11y(active: Int) {
            pages.forEachIndexed { index, page ->
                page.importantForAccessibility = if (index == active) {
                    View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                } else {
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                }
            }
        }

        private val rtl: Boolean
            get() = L10n.isFa

        fun setPage(index: Int, animate: Boolean) {
            if (index !in pages.indices || index == currentPage) return
            val from = pages[currentPage]
            val to = pages[index]
            val forward = index > currentPage
            // Incoming starts on the side it logically lives:
            // end side going forward in LTR, start side in RTL.
            val sign = if (forward != rtl) 1f else -1f
            val generation = ++transitionGeneration
            // A rapid second tap reverses mid-slide: both
            // pages keep the translations they stand at and
            // slide back from there. Snapping the incoming
            // page to a full width teleported it across the
            // sheet before it slid.
            val toWasVisible = to.visibility == View.VISIBLE
            pages.forEach { it.animate().cancel() }
            currentPage = index
            onPageChanged(index)
            markA11y(index)
            to.visibility = View.VISIBLE
            // Height is the incoming page from this frame,
            // not from the slide's end.
            requestLayout()
            if (!animate || !ValueAnimator.areAnimatorsEnabled() || width == 0) {
                from.visibility = View.GONE
                from.translationX = 0f
                to.translationX = 0f
                return
            }
            if (!toWasVisible) to.translationX = sign * width
            from.animate().translationX(-sign * width)
                .setDuration(DesignTokens.Motion.TabMs)
                .setInterpolator(DesignTokens.Motion.emphasized())
                .withEndAction {
                    if (generation == transitionGeneration &&
                        pages[currentPage] != from
                    ) {
                        from.visibility = View.GONE
                        from.translationX = 0f
                    }
                }.start()
            to.animate().translationX(0f)
                .setDuration(DesignTokens.Motion.TabMs)
                .setInterpolator(DesignTokens.Motion.emphasized())
                .start()
        }
    }

    private inner class SheetScrollView(
        private val session: SheetSession,
    ) : ScrollView(this@MainActivity) {
        init {
            // No visible scroll bar in any sheet either
            // (user order 2026-12-20).
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
        }
        private var lastRawY = 0f
        private var totalDrag = 0f
        /** Finger-down distance swept while content sits at its top. */
        private var topPullPx = 0f
        private var takingOver = false
        /** Content actually scrolled in this gesture: the drag is established, no second slop. */
        private var contentScrolled = false
        private var downScrollY = 0
        private var tracker: VelocityTracker? = null
        private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
        private val slopPx: Int =
            ViewConfiguration.get(this@MainActivity).scaledTouchSlop

        // One continuous fling across sheet and content
        // (device report 2026-12-27: momentum stopped at
        // finger lift in every menu). The platform fling
        // scrolls content alone and dies at its edges, and
        // the sheet settle expands or shrinks alone and
        // dies at its rest, so a flick that crossed from
        // one to the other stopped dead at the seam. This
        // scroller runs one virtual position instead:
        // upward travel expands the sheet first and the
        // leftover scrolls content, downward travel
        // scrolls content to its top first and the
        // leftover shrinks then closes the sheet, all at
        // the finger's release velocity with platform
        // friction, no stop and restart at the seam.
        private val flingScroller = OverScroller(this@MainActivity)
        private var flingLastY = 0
        private var flingDirection = 0

        private fun maxScrollYPx(): Int {
            val range = computeVerticalScrollRange()
            val extent = computeVerticalScrollExtent()
            return (range - extent).coerceAtLeast(0)
        }

        override fun fling(velocityY: Int) {
            if (velocityY == 0 || height == 0 || session.isDismissed) return
            val upTravel = session.nestedUpTravelPx.roundToInt() +
                (maxScrollYPx() - scrollY).coerceAtLeast(0)
            val downTravel = scrollY +
                session.nestedDownTravelPx.roundToInt()
            val bound = if (velocityY > 0) upTravel else downTravel
            if (bound <= 0) return
            flingDirection = if (velocityY > 0) 1 else -1
            flingLastY = 0
            flingScroller.fling(
                0, 0, 0, velocityY,
                0, 0, -downTravel, upTravel,
            )
            postInvalidateOnAnimation()
        }

        private fun abortFling() {
            if (!flingScroller.isFinished) flingScroller.abortAnimation()
            flingDirection = 0
        }

        override fun computeScroll() {
            super.computeScroll()
            if (flingScroller.isFinished) return
            if (!flingScroller.computeScrollOffset()) {
                finishFling()
                return
            }
            val y = flingScroller.currY
            val delta = y - flingLastY
            flingLastY = y
            if (delta > 0) {
                val leftover = session.applyNestedDelta(delta.toFloat())
                if (leftover > 0) scrollBy(0, leftover)
            } else if (delta < 0) {
                val contentDelta = minOf(scrollY, -delta)
                if (contentDelta > 0) scrollBy(0, -contentDelta)
                val sheetDelta = -delta - contentDelta
                if (sheetDelta > 0) {
                    session.applyNestedDelta(-sheetDelta.toFloat())
                }
            }
            // A downward fling that carried the sheet to
            // its exit travel is done, however much
            // momentum the scroller still holds: letting
            // it decay unseen kept the full-screen dialog
            // window over the app, eating every tap for
            // about a second after the menu had visibly
            // closed (device report 2026-12-27). Finish
            // now; finishFling dismisses from here.
            if (flingDirection < 0 &&
                session.nestedDownTravelPx <= 1f
            ) {
                flingScroller.abortAnimation()
                finishFling()
                return
            }
            if (session.isDismissed) {
                abortFling()
                return
            }
            postInvalidateOnAnimation()
        }

        private fun finishFling() {
            val direction = flingDirection
            flingDirection = 0
            if (direction == 0 || session.isDismissed) return
            // Momentum spent between rests settles to the
            // nearer rest; momentum that carried the sheet
            // to its exit travel closes it. At maximum or
            // at rest with content scrolled, nothing moves.
            if (session.nestedDownTravelPx <= 1f) {
                session.settleRelease(session.minFlingVelocity + 1f)
            } else if (session.nestedBetweenRests) {
                session.settleRelease(0f)
            }
        }

        /** The history glide owns the platform scroller after this. */
        fun abortSheetFling() = abortFling()

        /**
         * The real end of a gesture on this list, with the
         * finger's velocity in the ScrollView.fling sign
         * (positive toward the top), zero for a cancel. Fires
         * for every release, taken over by the sheet or not,
         * after the content has had the event. This is the
         * one release a listener can trust: the synthetic
         * ACTION_CANCEL that hands a drag to the sheet also
         * reaches touch listeners with the finger still down,
         * and the real release of a taken-over gesture never
         * reaches them at all, so a listener reading either
         * as the end of the touch is wrong both ways. Only
         * the history sheet sets it; every other sheet
         * leaves it null.
         */
        var onRealTouchEnd: ((velocityY: Float, cancelled: Boolean) -> Unit)? = null

        /**
         * Ends the content's own drag when the sheet takes
         * the gesture over. The finger is still down: this
         * cancel is not a release and nothing may read it
         * as one (see onRealTouchEnd).
         */
        private fun dispatchSyntheticCancel(event: MotionEvent) {
            val cancel = MotionEvent.obtain(event).apply {
                action = MotionEvent.ACTION_CANCEL
            }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    abortFling()
                    activePointerId = event.getPointerId(0)
                    lastRawY = event.rawY
                    totalDrag = 0f
                    topPullPx = 0f
                    takingOver = false
                    contentScrolled = false
                    downScrollY = scrollY
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().also { session.addRawMovement(it, event) }
                    // The touch owns the sheet from this frame:
                    // no enter or settle animation travels
                    // against the finger.
                    session.grabForTouch()
                    return super.dispatchTouchEvent(event)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // A second finger never moves the sheet: the
                    // active pointer keeps ownership, so rawY of
                    // another finger cannot jump the drag.
                    tracker?.let { session.addRawMovement(it, event) }
                    return if (takingOver) true else super.dispatchTouchEvent(event)
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    tracker?.let { session.addRawMovement(it, event) }
                    if (event.getPointerId(event.actionIndex) == activePointerId &&
                        event.pointerCount > 1
                    ) {
                        // Hand ownership to the remaining finger
                        // at its own position: totalDrag stands,
                        // lastRawY rebases, no jump.
                        val newIndex = if (event.actionIndex == 0) 1 else 0
                        activePointerId = event.getPointerId(newIndex)
                        lastRawY = event.getRawY(newIndex)
                        tracker?.clear()
                        tracker?.let { session.addRawMovement(it, event) }
                    }
                    return if (takingOver) true else super.dispatchTouchEvent(event)
                }
                MotionEvent.ACTION_MOVE -> {
                    val pointerIndex = event.findPointerIndex(activePointerId)
                    if (pointerIndex < 0) {
                        return if (takingOver) true else super.dispatchTouchEvent(event)
                    }
                    tracker?.let { session.addRawMovement(it, event) }
                    val rawY = event.getRawY(pointerIndex)
                    val dy = lastRawY - rawY
                    lastRawY = rawY
                    totalDrag += dy
                    if (!takingOver) {
                        // Downward transfer is measured from the
                        // content top, not from touch-down: a
                        // sweep that scrolls content up to its
                        // top and keeps going hands only the
                        // past-the-top distance to the sheet.
                        // totalDrag would hand it the whole
                        // gesture and the sheet would jump.
                        val scrollBefore = scrollY
                        topPullPx = when {
                            dy < 0f && scrollBefore > 0 &&
                                scrollBefore + dy > 0f -> 0f
                            dy < 0f && scrollBefore > 0 ->
                                -(scrollBefore + dy)
                            dy < 0f -> topPullPx - dy
                            dy > 0f -> 0f
                            else -> topPullPx
                        }
                        // Nested pre-scroll order, BottomSheetBehavior
                        // copy: once the drag is established (content
                        // already scrolled in this gesture, or this
                        // very move carried it to its top), the first
                        // past-the-top delta goes to the sheet whole,
                        // in the same move. A second touch slop here
                        // was the midway stop: content at its top,
                        // finger still sweeping, nothing moving.
                        // Slop is paid only once, by a gesture that
                        // starts at the top, to tell drag from tap.
                        val dragEstablished = contentScrolled || scrollBefore > 0 ||
                            kotlin.math.abs(totalDrag - dy) > slopPx
                        if (dy < 0f && topPullPx > 0f &&
                            (dragEstablished || topPullPx > slopPx) &&
                            session.shouldConsumeNested(false, 0)
                        ) {
                            takingOver = true
                            if (scrollBefore > 0) scrollTo(0, 0)
                            dispatchSyntheticCancel(event)
                            // The whole past-the-top distance,
                            // slop included: content never
                            // scrolled it, so subtracting slop
                            // left the sheet lagging the finger
                            // by that much for the whole drag.
                            session.applyNestedDelta(-topPullPx)
                            return true
                        }
                        if (totalDrag > slopPx &&
                            session.shouldConsumeNested(true, scrollY)
                        ) {
                            takingOver = true
                            dispatchSyntheticCancel(event)
                            val first = totalDrag - slopPx
                            val leftover = session.applyNestedDelta(first)
                            if (leftover > 0) scrollBy(0, leftover)
                            return true
                        }
                        val handled = super.dispatchTouchEvent(event)
                        if (scrollY != downScrollY) contentScrolled = true
                        return handled
                    }
                    if (dy < 0f && scrollY > 0) {
                        // Reversing inside a taken-over gesture:
                        // content scrolls back to its top first,
                        // only the leftover past the top moves
                        // the sheet, the same nested order.
                        val target = maxOf(0, scrollY + dy.roundToInt())
                        val consumed = (target - scrollY).toFloat()
                        scrollTo(0, target)
                        val leftoverDy = dy - consumed
                        if (leftoverDy < 0f) {
                            session.applyNestedDelta(leftoverDy)
                        }
                        return true
                    }
                    val leftover = session.applyNestedDelta(dy)
                    if (leftover > 0) scrollBy(0, leftover)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    var velocityY = 0f
                    tracker?.let {
                        session.addRawMovement(it, event)
                        it.computeCurrentVelocity(1000, session.maxFlingVelocity)
                        velocityY = it.yVelocity
                        it.recycle()
                    }
                    tracker = null
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    topPullPx = 0f
                    val cancelled =
                        event.actionMasked == MotionEvent.ACTION_CANCEL
                    if (!takingOver) {
                        val handled = super.dispatchTouchEvent(event)
                        // The grab may have frozen an enter or
                        // settle mid-travel; a tap or a content
                        // scroll hands the sheet back to its
                        // nearer rest instead of leaving it
                        // parked between heights.
                        session.resumeAfterTouch()
                        onRealTouchEnd?.invoke(
                            if (cancelled) 0f else velocityY, cancelled,
                        )
                        return handled
                    }
                    takingOver = false
                    if (cancelled) {
                        session.cancelDrag()
                        onRealTouchEnd?.invoke(0f, true)
                        return true
                    }
                    if (kotlin.math.abs(velocityY) >
                        session.minFlingVelocity
                    ) {
                        // One fling across the seam both ways:
                        // up expands then scrolls, down
                        // shrinks then closes, at the
                        // finger's velocity. Settling the
                        // sheet alone stopped the sweep at
                        // finger lift (2026-12-27).
                        fling((-velocityY).roundToInt())
                    } else {
                        session.settleRelease(velocityY)
                    }
                    onRealTouchEnd?.invoke(velocityY, false)
                    return true
                }
                else -> return super.dispatchTouchEvent(event)
            }
        }
    }
    // ---------------------------------------------------------- center panel machinery
    // Same dismissal contract as SheetSession, centered: every
    // exit animates, callbacks fire once, landscape menus may
    // stretch to the top. Panels stack over sheets by window
    // order; duplicate-open guards live with each panel.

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
    private inner class CenterPanelSession(
        // Menus stretch to the top in landscape; the small
        // first-run and always-on dialogues keep their wrap shape.
        stretchMenu: Boolean = true,
        // The announcement dialogue also keeps its wrap shape,
        // height adjusted to its content and never fixed, but
        // its panel may grow only to the settings menu height
        // before its content scrolls. It stays a floating
        // centered panel with scrim and margins at that cap,
        // never a fullscreen sheet.
        private val capAtSettingsHeight: Boolean = false,
        // The announcement dialogue wears the donation card's
        // flowing glow behind its whole panel (user order
        // 2026-12-21): same drawable, same controller, same
        // contrast budget, so its text wears onPrimary. Every
        // other panel keeps the plain surface.
        private val flowingGlow: Boolean = false,
    ) {
        private val stretchToTop: Boolean = stretchMenu && menuStretchLandscape
        // In landscape the capped dialogue floats with the
        // settings menu margins and top spacing, the same space
        // above the panel as below it, without taking the
        // settings menu fixed stretched height.
        private val settingsFloating: Boolean =
            capAtSettingsHeight && menuStretchLandscape
        private val dialog: Dialog
        private val scrim: View
        val panel: LinearLayout
        /** Fires once when dismissal finished and the window is gone. */
        var onDismissed: (() -> Unit)? = null
        private val dismissCallbacks = ArrayList<() -> Unit>()
        private val dismissStartedCallbacks = ArrayList<() -> Unit>()
        private var dismissStartedFired = false
        private var finished = false
        private var countedOpen = false

        /** Adds a finished-dismissal callback without replacing earlier ones. */
        fun addOnDismissed(callback: () -> Unit) {
            dismissCallbacks.add(callback)
        }

        /** Cleanup that must run the moment leaving begins. */
        fun addOnDismissStarted(callback: () -> Unit) {
            dismissStartedCallbacks.add(callback)
        }

        private fun noteDismissStarted() {
            if (dismissStartedFired) return
            dismissStartedFired = true
            // Leaving begins: the flowing glow freezes with
            // the panel, never animating behind the exit.
            glowController?.stop()
            for (callback in dismissStartedCallbacks.toList()) callback()
            dismissStartedCallbacks.clear()
        }

        private var dismissing = false
        private var panelAnimator: ValueAnimator? = null
        private var animGen = 0
        private var shownFraction = 0f
        private val risePx: Float = dp(8).toFloat()
        // The flowing glow driver when flowingGlow stands,
        // assigned in init once the panel exists. Dismissal
        // freezes it; attach, window visibility and view
        // visibility pause and resume it through the panel's
        // own overrides, the donation card's battery road.
        private var glowController: FlowingGlowController? = null
        /**
         * While this answers true, dismiss() refuses: scrim,
         * back and programmatic dismissal all take that one
         * road, so the announcement dismiss delay locks every
         * exit with a single gate. dismissNow, the teardown
         * road, never consults it, so recreation and activity
         * finish still take the window down at once.
         */
        var dismissGate: (() -> Boolean)? = null

        /** True once dismissal has begun; late callbacks check it before touching the panel's views. */
        val isDismissed: Boolean get() = dismissing

        /** True when this menu stretches to the top in landscape. */
        val stretchedToTop: Boolean get() = stretchToTop

        /**
         * The panel chrome height: the top spacer plus the
         * bottom padding. Content that caps itself against
         * [settingsHeightCapPx] subtracts this, its own pinned
         * footer and the footer margin, so the whole panel,
         * not just the scroll, stops at the cap.
         */
        fun chromeHeightPx(): Int =
            dp(
                if (stretchToTop || settingsFloating) {
                    DesignTokens.Space.S1
                } else {
                    DesignTokens.Space.S3
                },
            ) + dp(DesignTokens.Component.SheetPaddingDp)

        /**
         * The settings menu panel height in this window, the
         * cap a capped dialogue grows to and never past. In
         * landscape the settings panel fills the space between
         * its equal top and bottom margins, floating over the
         * scrim, so the cap is the window height less those
         * margins. In portrait the settings panel is its top
         * spacer, its fixed header and its bottom padding
         * around a scroll capped at SheetMaxFraction of the
         * window and at 94 percent less the header room, and
         * the panel itself never passes 94 percent less its
         * margins. The same arithmetic, with the live margins
         * the inset road last set, so rotation, split windows
         * and keyboard insets all land on the settings height
         * of the window as it stands.
         */
        fun settingsHeightCapPx(): Int {
            val lp = panel.layoutParams as? FrameLayout.LayoutParams
            val margins = (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0)
            if (menuStretchLandscape) {
                return (windowHeightPx() - margins)
                    .coerceAtLeast(dp(96))
            }
            val panelCap = (pctH(0.94f) - margins)
                .coerceAtLeast(dp(96))
            val settingsChrome = dp(DesignTokens.Space.S3) +
                dp(DesignTokens.Component.MinTouchDp) +
                dp(DesignTokens.Component.SheetPaddingDp)
            val settingsScrollCap = minOf(
                pctH(DesignTokens.Component.SheetMaxFraction),
                (pctH(0.94f) - dp(120)).coerceAtLeast(dp(96)),
            )
            return minOf(panelCap, settingsChrome + settingsScrollCap)
        }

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
            panel = object : LinearLayout(this@MainActivity) {
                override fun onMeasure(
                    widthMeasureSpec: Int,
                    heightMeasureSpec: Int,
                ) {
                    // Fit the window: a centered panel taller than
                    // a landscape or split window clips its header
                    // (the settings tick) off screen. The scroll
                    // inside takes the squeeze, the header stays.
                    val lp = layoutParams as? FrameLayout.LayoutParams
                    val margins = (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0)
                    if (stretchToTop &&
                        MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
                    ) {
                        // Stretched landscape menu: the exact height
                        // the inset road set, top space equal to
                        // the bottom space. The scroll inside
                        // takes the room, never a 94 percent cap.
                        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                        return
                    }
                    val cap = if (capAtSettingsHeight) {
                        settingsHeightCapPx()
                    } else {
                        (pctH(0.94f) - margins).coerceAtLeast(dp(96))
                    }
                    val capped = MeasureSpec.makeMeasureSpec(
                        cap, MeasureSpec.AT_MOST,
                    )
                    super.onMeasure(widthMeasureSpec, capped)
                }

                // The flowing glow, when this panel wears it,
                // runs only while the panel stands attached
                // and visible: the donation card's battery
                // road, through the shared controller.
                override fun onAttachedToWindow() {
                    super.onAttachedToWindow()
                    this@CenterPanelSession.glowController?.update()
                }

                override fun onDetachedFromWindow() {
                    this@CenterPanelSession.glowController?.detach()
                    super.onDetachedFromWindow()
                }

                override fun onWindowVisibilityChanged(
                    visibility: Int,
                ) {
                    super.onWindowVisibilityChanged(visibility)
                    this@CenterPanelSession.glowController?.update()
                }

                override fun setVisibility(visibility: Int) {
                    super.setVisibility(visibility)
                    this@CenterPanelSession.glowController?.update()
                }
            }.apply {
                orientation = LinearLayout.VERTICAL
                // The panel owns every touch that lands on it. Without
                // this, a touch on a non-clickable area falls through
                // to the scrim and dismisses: sweeping across the
                // settings closed it, against the user's ruling.
                setOnTouchListener { _, _ -> true }
                val pad = DesignTokens.Component.SheetPaddingDp
                setPadding(dp(pad), 0, dp(pad), dp(pad))
                // The announcement panel's whole background is
                // the donation card's flowing glow; only the
                // background travels, the text on it stands
                // constant in onPrimary. Other panels keep the
                // plain surface.
                background = if (flowingGlow) {
                    FlowingGlowDrawable(
                        palette,
                        dp(DesignTokens.Radius.SheetTop).toFloat(),
                    ).also {
                        glowController =
                            FlowingGlowController(this, it)
                    }
                } else {
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius =
                            dp(DesignTokens.Radius.SheetTop).toFloat()
                        setColor(palette.surfaceContainerLow)
                    }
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
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    gravity = Gravity.CENTER
                    // The main window's last insets stand from the
                    // first frame; the listener below reaffirms
                    // them with this window's own dispatch.
                    bottomMargin = lastBarInsetsPx[3] + dp(8)
                    topMargin = if (stretchToTop || settingsFloating) {
                        // Same space as below, and clear of the
                        // top inset: mirroring the bottom inset
                        // alone slid a landscape panel under a
                        // taller status or cutout inset.
                        maxOf(lastBarInsetsPx[1], lastBarInsetsPx[3]) + dp(8)
                    } else {
                        lastBarInsetsPx[1] + dp(8)
                    }
                    // Equal side margins, larger inset both
                    // sides, or Gravity.CENTER centers inside
                    // the remaining area and the panel sticks
                    // toward the smaller inset in landscape.
                    val sideMargin = maxOf(lastBarInsetsPx[0], lastBarInsetsPx[2]) + dp(8)
                    leftMargin = sideMargin
                    rightMargin = sideMargin
                    // Width inside the margins: 90 percent of
                    // the room the insets leave, capped on a
                    // tablet. Width plus margins past the
                    // window clipped the panel edge in
                    // landscape with a side cutout.
                    width = minOf(
                        dp(DesignTokens.Component.MaxPanelWidthDp),
                        ((windowWidthPx() - 2 * sideMargin) * 0.90f)
                            .roundToInt().coerceAtLeast(dp(96)),
                    )
                    if (stretchToTop) {
                        height = (windowHeightPx() - topMargin -
                            bottomMargin).coerceAtLeast(dp(96))
                    }
                },
            )
            root.setOnApplyWindowInsetsListener { _, insets ->
                val bars = barInsets(insets)
                val params = panel.layoutParams as FrameLayout.LayoutParams
                // The keyboard stands in for the navigation bar
                // at the bottom; the top keeps the little
                // navigation space, so a stretched panel shrinks
                // between them instead of sliding under either.
                params.bottomMargin = maxOf(bars[3], imeBottom(insets)) + dp(8)
                if (stretchToTop || settingsFloating) {
                    // Same space from the top as from the
                    // bottom, and clear of the top inset
                    // itself. A stretched menu fills
                    // everything between; a capped dialogue
                    // only may grow to that height, its own
                    // content deciding the rest.
                    params.topMargin = maxOf(bars[1], bars[3]) + dp(8)
                    if (stretchToTop) {
                        params.height =
                            (windowHeightPx() - params.topMargin -
                                params.bottomMargin).coerceAtLeast(dp(96))
                    }
                } else {
                    params.topMargin = bars[1] + dp(8)
                }
                val sideMargin = maxOf(bars[0], bars[2]) + dp(8)
                params.leftMargin = sideMargin
                params.rightMargin = sideMargin
                params.width = minOf(
                    dp(DesignTokens.Component.MaxPanelWidthDp),
                    ((windowWidthPx() - 2 * sideMargin) * 0.90f)
                        .roundToInt().coerceAtLeast(dp(96)),
                )
                panel.layoutParams = params
                insets
            }
            // No top edge border line (user order 2026-12-12):
            // the sheet edge is clean, the handle below stays.
            // The top spacing a sheet's drag zone would have given.
            panel.addView(
                View(this@MainActivity),
                LinearLayout.LayoutParams(
                    1,
                    // Stretched or settings-capped landscape
                    // panel: the title rides all the way up
                    // under the panel top.
                    if (stretchToTop || settingsFloating) {
                        dp(DesignTokens.Space.S1)
                    } else {
                        dp(DesignTokens.Space.S3)
                    },
                ),
            )
            dialog = Dialog(this@MainActivity)
            // Edge to edge before content: the root is the
            // whole window, scrim over header and footer
            // strips included (applyDialogEdgeToEdge).
            dialog.window?.let { applyDialogEdgeToEdge(it) }
            localeTextDirection(root)
            dialog.setContentView(root)
            // No platform window animation beside our
            // own: the Material dialog theme fades the
            // whole window in and out while the sheet
            // itself translates and the scrim fades, so
            // opening and closing showed the sheet twice
            // overlapping, once at rest fading and once
            // travelling (device video 2026-12-28). The
            // manual enter and exit own the motion alone.
            dialog.window?.setWindowAnimations(0)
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
                applyCutoutMode(this)
                // Resize, never pan: the insets road above moves
                // the menu over the keyboard with its title
                // standing, instead of the platform shoving the
                // whole window up and hiding the top.
                setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
                )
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
                applySystemBarAppearance(this)
            }
        }

        /** True when the dialog window actually opened. */
        fun show(): Boolean {
            if (!alive() || dialog.isShowing || dismissing || finished) {
                if (!dialog.isShowing) {
                    dismissing = true
                    noteDismissStarted()
                    noteDismissed()
                }
                return false
            }
            if (runCatching { dialog.show() }.isFailure) {
                dismissing = true
                noteDismissStarted()
                noteDismissed()
                return false
            }
            livePanels.add(this)
            panel.rootView.requestApplyInsets()
            countedOpen = true
            openOverlayCount++
            glowController?.start()
            if (!ValueAnimator.areAnimatorsEnabled()) {
                applyFraction(1f)
                return true
            }
            animatePanel(
                1f,
                DesignTokens.Motion.SheetEnterMs,
                DesignTokens.Motion.emphasizedDecelerate(),
                onEnd = null,
            )
            return true
        }

        private fun noteDismissed() {
            if (finished) return
            finished = true
            if (countedOpen) {
                countedOpen = false
                openOverlayCount = (openOverlayCount - 1).coerceAtLeast(0)
            }
            livePanels.remove(this)
            onDismissed?.invoke()
            for (callback in dismissCallbacks.toList()) callback()
            dismissCallbacks.clear()
        }

        /** The one and only way the panel leaves. Safe to call twice. */
        fun dismiss() {
            if (dismissing || finished) return
            // The dismiss gate (the announcement delay) locks
            // scrim, back and buttons alike, since all three
            // arrive here. A panel whose window never opened
            // still cleans up below, gate or not.
            if (dialog.isShowing && dismissGate?.invoke() == true) {
                return
            }
            if (!dialog.isShowing) {
                dismissing = true
                noteDismissStarted()
                noteDismissed()
                return
            }
            dismissing = true
            noteDismissStarted()
            // Same touch road as the sheets: the leaving
            // panel window stops eating touches at exit
            // start, so the app under it answers taps
            // while the fade runs (2026-12-27).
            dialog.window?.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            )
            if (!ValueAnimator.areAnimatorsEnabled()) {
                runCatching { dialog.dismiss() }
                noteDismissed()
                return
            }
            // Closing leaves on the accelerate curve at the
            // sheet-exit token, quicker than the entrance
            // arrived: the M3 asymmetry (user order
            // 2026-12-25, replacing the equal-speed road).
            animatePanel(
                0f,
                DesignTokens.Motion.SheetExitMs,
                DesignTokens.Motion.emphasizedAccelerate(),
                onEnd = {
                    runCatching { dialog.dismiss() }
                    noteDismissed()
                },
            )
        }

        /** Instant exit, including mid exit-animation: no orphan window. */
        fun dismissNow() {
            if (finished) return
            dismissing = true
            animGen++
            panelAnimator?.cancel()
            panelAnimator = null
            noteDismissStarted()
            runCatching { dialog.dismiss() }
            noteDismissed()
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

                    override fun onAnimationCancel(animation: Animator) {
                        if (gen == animGen) onEnd?.invoke()
                    }
                })
                start()
            }
        }
    }

    // ------------------------------------------------- share proxy panel

    /**
     * Share proxy panel (user order 2026-12-12): a floating
     * centered panel like Settings (CenterPanelSession, same
     * chrome, animation and dismissal), not a bottom sheet. The
     * top button opens the local network QR at once, with a plain
     * guide. Settings keeps the sharing switch, credentials and
     * port. Sharing off, the default since 2026-12-21, the panel
     * is only the enable-first message under the title: no QR,
     * address, credentials or selectable text, and no poll
     * behind it.
     */
    private fun showShareProxyPanel() {
        if (sharePanelOpen) return
        sharePanelOpen = true
        registerOverlay(OverlayKind.SHARE)
        val session = CenterPanelSession()
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Structured snapshot with credential hashes: the
        // panel compares standing state without retaining
        // the password, or the QR URI that carries it, in
        // a field for the panel's whole life.
        var lastSnapshot: List<Any?>? = null
        var qrUriShownHash: Int? = null
        var qrBitmapUriHash: Int? = null
        var qrBitmap: android.graphics.Bitmap? = null

        // One guide card shape for every state, phone and tablet
        // alike: the same card the enabled panel always wore.
        fun guideCard(guide: String): LinearLayout {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(palette.surfaceContainer, DesignTokens.Radius.Card + 8)
                setPadding(dp(18), dp(16), dp(18), dp(16))
            }
            card.addView(TextView(this).startAligned().apply {
                text = L10n.t(guide)
                textSize = DesignTokens.Type.Body
                setTextColor(palette.onSurface)
                setLineSpacing(0f, 1.3f)
            })
            return card
        }

        // The panel is live, not a snapshot: phase, network address,
        // port and credentials are re-read on the refresh cadence
        // while it is open, and the content rebuilds only when one
        // of them actually changed. A QR made for a hotspot the
        // phone has left, or for a session that has since
        // disconnected, must not sit there looking ready.
        // Sharing off renders once and stops there: only the
        // enable-first message, no address, port or credential
        // read at all, and the poll below does not repost, so a
        // disabled share page shows nothing a guest could dial
        // and costs no wakeups behind the message.
        fun render() {
            if (session.isDismissed || !alive()) return
            if (!Engine.lanSharing(this)) {
                if (lastSnapshot == listOf<Any?>("sharing-off")) return
                lastSnapshot = listOf("sharing-off")
                content.removeAllViews()
                content.addView(
                    guideCard(
                        "Sharing is off.\n" +
                            "Turn on Share on local network in Settings, then reconnect.",
                    ),
                    topMarginParams(),
                )
                return
            }
            val address = Engine.lanShareAddress(this)
            val phase = Engine.phase
            val port = Engine.lanPort(this)
            val auth = Engine.lanAuthEnabled(this)
            val username = Engine.lanUsername(this)
            val password = Engine.lanPassword(this)
            val snapshot = listOf<Any?>(
                address?.ip ?: "", address?.hotspot, phase, port, auth,
                username.hashCode(), username.length,
                password.hashCode(), password.length,
            )
            if (snapshot == lastSnapshot) return
            lastSnapshot = snapshot
            content.removeAllViews()
            // Enabled with no Wi-Fi, hotspot or other LAN road
            // stands as its own honest state, distinct from
            // sharing off above and from disconnected below:
            // the guide names the missing network, the status
            // names the connection, and no QR, address or URI
            // is shown, because there is no address a guest
            // could dial. The poll is live, so joining Wi-Fi
            // or starting the hotspot lands the QR here
            // without reopening the panel.
            val guide = when {
                address == null -> "No local network found.\n" +
                    "Join Wi-Fi or start your hotspot."
                address.hotspot -> "1. Join this phone's hotspot.\n" +
                    "2. Scan the QR with a proxy app.\n" +
                    "3. Connect in that app."
                else -> "1. Join the same Wi-Fi as this phone.\n" +
                    "2. Scan the QR with a proxy app.\n" +
                    "3. Connect in that app."
            }
            val guideCard = guideCard(guide)
            val status = when {
                address == null && phase == Engine.Phase.CONNECTED ->
                    "WayOut is connected."
                address == null &&
                    (phase == Engine.Phase.OFF || phase == Engine.Phase.FAILED) ->
                    "WayOut is not connected. Connect first."
                address == null -> "WayOut is connecting."
                phase == Engine.Phase.CONNECTED -> "Ready to scan."
                phase == Engine.Phase.OFF || phase == Engine.Phase.FAILED ->
                    "WayOut is not connected. Connect first, then scan."
                else -> "WayOut is connecting. Wait for Connected, then scan."
            }
            guideCard.addView(TextView(this).startAligned().apply {
                text = L10n.t(status)
                textSize = DesignTokens.Type.Detail
                typeface = rajdhaniSemiBold
                setTextColor(
                    if (address != null && phase == Engine.Phase.CONNECTED) {
                        palette.primary
                    } else {
                        palette.onSurfaceVariant
                    },
                )
                setPadding(0, dp(10), 0, 0)
            })
            content.addView(guideCard, topMarginParams())

            if (address != null) {
                val uri = Engine.lanShareUri(address.ip, port, auth, username, password)
                val qrSize = minOf(pctW(0.62f), pctH(0.32f))
                val qrView = ImageView(this).apply {
                    contentDescription = L10n.t("QR code for the local network proxy")
                    setPadding(
                        dp(DesignTokens.Space.S1), dp(DesignTokens.Space.S1),
                        dp(DesignTokens.Space.S1), dp(DesignTokens.Space.S1),
                    )
                    background = rounded(Color.WHITE, DesignTokens.Radius.Chip)
                }
                val qrNote = TextView(this).centerAligned().apply {
                    text = L10n.t("Making QR code")
                    textSize = DesignTokens.Type.Detail
                    setTextColor(palette.onSurfaceVariant)
                    setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
                }
                content.addView(
                    qrView,
                    LinearLayout.LayoutParams(qrSize, qrSize).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        topMargin = pctH(0.018f)
                    },
                )
                content.addView(qrNote)
                // QR encoding runs off the UI thread, at the size
                // actually shown, and a failure says so instead of
                // leaving a blank white square.
                qrUriShownHash = uri.hashCode()
                val bitmapSize = qrSize.coerceIn(dp(192), dp(512))
                // Same URI, same QR: a snapshot change that does
                // not change the URI (phase, hotspot flag) must
                // not blank and re-encode the code. The cached
                // bitmap lands synchronously, no flicker.
                val cached = qrBitmap
                if (cached != null && qrBitmapUriHash == uri.hashCode()) {
                    qrView.setImageBitmap(cached)
                    qrNote.visibility = View.GONE
                } else {
                    Thread({
                        val bitmap = createQrBitmap(uri, bitmapSize)
                        handler.post {
                            if (session.isDismissed || !alive() ||
                                qrUriShownHash != uri.hashCode()
                            ) {
                                return@post
                            }
                            if (bitmap != null) {
                                qrBitmap = bitmap
                                qrBitmapUriHash = uri.hashCode()
                                qrView.setImageBitmap(bitmap)
                                qrNote.visibility = View.GONE
                            } else {
                                qrNote.text = L10n.t("QR code could not be made. Use the address below.")
                            }
                        }
                    }, "wayout-share-qr").apply { isDaemon = true }.start()
                }
                content.addView(TextView(this).centerAligned().apply {
                    text = (if (address.hotspot) L10n.t("Hotspot gateway ") else "") +
                        L10n.isolate("${address.ip}:$port")
                    textSize = DesignTokens.Type.Body
                    typeface = Typeface.MONOSPACE
                    setTextColor(palette.onSurface)
                    setTextIsSelectable(true)
                    setPadding(0, dp(DesignTokens.Space.S2), 0, 0)
                })
                content.addView(TextView(this).centerAlignedLtr().apply {
                    // Exact share URI, plain and selectable, as
                    // ordered: what scans is what reads.
                    text = uri
                    textSize = DesignTokens.Type.Detail
                    typeface = Typeface.MONOSPACE
                    setTextColor(palette.onSurfaceVariant)
                    setTextIsSelectable(true)
                    setPadding(dp(8), dp(4), dp(8), dp(8))
                })
            }
        }

        val poll = object : Runnable {
            override fun run() {
                if (session.isDismissed || !alive()) return
                // Stopped activity: render nothing nobody can
                // see. onStart reposts this poll on return.
                if (!activityStarted) return
                render()
                // Sharing off, the message above is static and
                // the poll stops: no guest poll behind a page
                // that shows nothing to dial. Enabling happens
                // in Settings, which cannot open over this
                // panel, so reopening the panel is the road
                // back to the live QR.
                if (Engine.lanSharing(this@MainActivity)) {
                    handler.postDelayed(this, 700)
                }
            }
        }
        sharePoll = poll
        session.addOnDismissStarted {
            handler.removeCallbacks(poll)
            if (sharePoll === poll) sharePoll = null
        }
        session.addOnDismissed {
            sharePanelOpen = false
            unregisterOverlay(OverlayKind.SHARE)
        }
        render()
        finishCenterPanel(session, "Share proxy", content, OverlayKind.SHARE)
        // The live poll exists only for the enabled panel; a
        // disabled panel never starts it.
        if (!session.isDismissed && activityStarted && Engine.lanSharing(this)) {
            handler.postDelayed(poll, 700)
        }
    }

    // ------------------------------------------------------- about panel

    private var aboutUpdateSubtitle: TextView? = null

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
                setHapticClickListener { onClick() }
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
        texts.addView(TextView(this).startAligned().apply {
            text = L10n.t(title)
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniSemiBold
            setTextColor(palette.onSurface)
        })
        texts.addView(TextView(this).startAligned().apply {
            text = L10n.t(subtitle)
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
        })
        row.addView(
            texts,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(12) },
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
     * copied and adapted to a floating centered panel like
     * Settings (CenterPanelSession, same chrome, animation and
     * dismissal), not a bottom sheet: explanation section, the
     * glowing donation card under it (user order 2026-12-21),
     * then GitHub, Releases, Check for updates and the
     * automatic update check switch. Share log stays in
     * settings.
     */
    private fun showAboutPanel() {
        if (aboutPanelOpen) return
        aboutPanelOpen = true
        registerOverlay(OverlayKind.ABOUT)
        val session = CenterPanelSession()
        session.addOnDismissed {
            aboutPanelOpen = false
            unregisterOverlay(OverlayKind.ABOUT)
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(TextView(this).startAligned().apply {
            text = L10n.isolate("WayOut " + BuildConfig.VERSION_NAME)
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(2), 0, 0)
        })

        // Two classy theme-aware sections: explanation rides the
        // primary container gradient, project and updates ride the
        // secondary container gradient. Palette colors only, so
        // Obsidian, Daylight, Pure black and System all stay right.
        fun sectionBackground(start: Int, end: Int): GradientDrawable =
            GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(start, end),
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(DesignTokens.Radius.Card + 8).toFloat()
                setStroke(dp(1), palette.outlineVariant)
            }
        fun sectionLabel(text: String): TextView = TextView(this).startAligned().apply {
            this.text = L10n.t(text)
            textSize = DesignTokens.Type.Label
            typeface = rajdhaniBold
            letterSpacing = if (L10n.language == L10n.ENGLISH) 0.12f else 0f
            setTextColor(palette.primary)
            setPaddingRelative(dp(2), 0, 0, dp(8))
        }
        val explanation = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = sectionBackground(
                palette.primaryContainer, palette.surfaceContainerHigh,
            )
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        explanation.addView(sectionLabel("ABOUT WAYOUT"))
        explanation.addView(TextView(this).startAligned().apply {
            text = L10n.t("WayOut chains your configs through an Aether WARP " +
                "MASQUE entry, so traffic reaches the exit config " +
                "through the tunnel and never beside it. Pick a " +
                "country, a saved exit, your own subscription, or " +
                "let Automatic choose. The first config that answers " +
                "and proves its exit serves, spares stay ready, and " +
                "a stalled exit is switched without dropping the tunnel.")
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
            setLineSpacing(0f, 1.25f)
        })
        content.addView(explanation, topMarginParams())

        // The donation card (user order 2026-12-21): always
        // visible, directly under the explanation and above
        // Project and Updates, the one saturated flowing card
        // in the panel. Its glow freezes the moment About
        // starts leaving and while the donation dialogue
        // covers it; detach freezes it too (DonationCardView).
        val donation = donationCard { showDonationDialog() }
        aboutDonationCard = donation
        session.addOnDismissStarted { donation.stopGlow() }
        session.addOnDismissed {
            if (aboutDonationCard === donation) {
                aboutDonationCard = null
            }
        }
        content.addView(donation, topMarginParams())

        val links = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = sectionBackground(
                palette.secondaryContainer, palette.surfaceContainerLow,
            )
            setPadding(0, dp(14), 0, dp(6))
        }
        links.addView(sectionLabel("PROJECT AND UPDATES").apply {
            setPaddingRelative(dp(18), 0, 0, dp(4))
        })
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
        links.addView(
            aboutRow(
                R.drawable.ic_share, "Telegram channel",
                "Discuss the app, report issues, request features",
                aboutExternalIcon(),
            ) { openExternal("https://t.me/WayOut_Proxy") },
        )
        val checkRow = aboutRow(
            R.drawable.ic_system_update, "Check for updates",
            updateStatus ?: "Check GitHub for a newer version",
        ) { }
        // Keep a live handle on the subtitle the row built.
        val checkTexts = checkRow.getChildAt(1) as LinearLayout
        val builtSubtitle = checkTexts.getChildAt(1) as TextView
        aboutUpdateSubtitle = builtSubtitle
        if (updateChecking) builtSubtitle.text = L10n.t("Checking...")
        session.addOnDismissStarted {
            if (aboutUpdateSubtitle === builtSubtitle) aboutUpdateSubtitle = null
        }
        checkRow.setHapticClickListener { checkForUpdates(builtSubtitle) }
        links.addView(checkRow)

        // The legacy network-off memory gates nothing: one
        // direct failure in Iran, where GitHub is filtered
        // direct, used to disable this switch and silence
        // the launch check forever. The switch shows the
        // user's own choice and stays flippable; a failed
        // launch check retries once through the tunnel.
        val networkOff = UpdatePrefs.networkOff(this)
        val autoSwitch = paletteSwitch(
            UpdateCheckPolicy.autoToggleChecked(
                UpdatePrefs.autoCheck(this), networkOff,
            ),
        ) { enabled ->
            UpdatePrefs.setAutoCheck(this, enabled)
            if (enabled) {
                // Turning it on is a launch moment of its own:
                // a check that never started starts now, an
                // armed retry schedules, and a pending offer
                // waits for this panel to close. All bounded
                // and behind the panel, never in its way.
                maybeAutoUpdateCheck()
                scheduleUpdateRetryIfConnected()
                offerPendingUpdate()
            }
        }
        autoSwitch.isEnabled = UpdateCheckPolicy.autoToggleEnabled(networkOff)
        autoSwitch.contentDescription = L10n.t("Automatic update check")
        links.addView(
            aboutRow(
                R.drawable.ic_autorenew, "Automatic update check",
                "Check on launch for a newer version",
                autoSwitch,
            ),
        )
        content.addView(links, topMarginParams())

        // Fork passport (user order 2026-12-20): upstream,
        // source, license, build commit and signing identity
        // inside the app itself, so ancestry is visible where
        // a renamed clone would have to strip it on purpose.
        // Neutral by design: a different signing identity is
        // stated plainly, never accused, and function is the
        // same for official builds and honest forks alike.
        val passport = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = sectionBackground(
                palette.primaryContainer, palette.surfaceContainerHigh,
            )
            setPadding(0, dp(14), 0, dp(6))
        }
        passport.addView(sectionLabel("PROVENANCE").apply {
            setPaddingRelative(dp(18), 0, 0, dp(4))
        })
        passport.addView(
            aboutRow(
                R.drawable.ic_code, "Upstream",
                "WayOut, AGPL-3.0-only, source on GitHub",
                aboutExternalIcon(),
            ) { openExternal(Provenance.SOURCE_URL) },
        )
        val official = Provenance.isOfficialCert(
            Provenance.installedCertSha256(this),
        )
        passport.addView(
            // No click road: a provenance fact is not an
            // action, so no ripple, haptic or focus stop.
            aboutRow(
                R.drawable.ic_system_update, "Signing identity",
                if (official) {
                    "Official WayOut signing key"
                } else {
                    "Different signing identity"
                },
            ),
        )
        passport.addView(
            aboutRow(
                R.drawable.ic_download, "Build",
                BuildConfig.VERSION_NAME + " (" +
                    BuildConfig.BUILD_COMMIT.take(12) + ")",
            ),
        )
        passport.addView(
            aboutRow(
                R.drawable.ic_code, "Flag artwork",
                "yammadev/flag-icons, MIT license",
            ) { openExternal("https://github.com/yammadev/flag-icons") },
        )
        content.addView(passport, topMarginParams())
        content.addView(TextView(this).startAligned().apply {
            text = L10n.t("Update checks talk only to GitHub. While connected " +
                "they ride the tunnel, never beside it.")
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(dp(4), dp(14), dp(4), dp(8))
        })
        finishCenterPanel(session, "About", content, OverlayKind.ABOUT)
    }

    /**
     * The donation card's face: heart badge, title and
     * subtitle standing perfectly still on DonationCardView's
     * flowing gradient, all in the palette's onPrimary, the
     * one color pair every theme guarantees against the flow
     * (see DonationCardView for the contrast budget). Bigger
     * heart and bolder title than the rows around it, because
     * this card is meant to be found first. The heart stands
     * on the physical left in every language, Persian
     * included (user order 2026-12-21), spanning both lines,
     * and the two lines start beside it: the card face reads
     * the same whichever language the app wears.
     */
    private fun donationCard(onTap: () -> Unit): DonationCardView {
        val card = DonationCardView(
            this, palette,
            dp(DesignTokens.Radius.Card + 8).toFloat(),
        )
        card.elevation = dp(4).toFloat()
        card.contentDescription = L10n.t("Support Me") +
            ". " + L10n.t("WayOut needs your love")
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // Physical left for the heart, even in the RTL
            // layout: this row does not mirror.
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        // The heart badge spans the full height of the two
        // lines beside it, heart centered inside.
        val heartBadge = FrameLayout(this).apply {
            background = rounded(
                alphaOf(card.onCardColor, 0.22f),
                DesignTokens.Radius.Card,
            )
        }
        heartBadge.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_favorite)
                setColorFilter(card.onCardColor)
                contentDescription = null
            },
            FrameLayout.LayoutParams(dp(34), dp(34)).apply {
                gravity = Gravity.CENTER
            },
        )
        row.addView(
            heartBadge,
            LinearLayout.LayoutParams(
                dp(60), LinearLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        texts.addView(TextView(this).startAligned().apply {
            text = L10n.t("Support Me")
            textSize = DesignTokens.Type.SheetTitle
            typeface = rajdhaniBold
            setTextColor(card.onCardColor)
        })
        texts.addView(TextView(this).startAligned().apply {
            text = L10n.t("WayOut needs your love")
            textSize = DesignTokens.Type.Detail
            setTextColor(card.onCardColor)
        })
        row.addView(
            texts,
            LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { marginStart = dp(14) },
        )
        card.addView(
            row,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        card.setHapticClickListener { onTap() }
        return card
    }

    /**
     * The donation dialogue (user order 2026-12-21): a
     * floating centered panel like the announcement dialogue,
     * wrap height capped at the settings menu height, content
     * scrolling only past the cap, never fullscreen. It lists
     * Donations.validEntries, one card per coin and network
     * with the address and copy button only, no QR codes
     * (user order 2026-12-21), and the wrong-network
     * caution at the very bottom, after the last entry.
     * A half-written entry never renders; if none
     * stands whole, the dialogue says honestly that the
     * addresses are coming soon, no dead button.
     * Opening it freezes the About card's glow behind it;
     * closing resumes the flow where it froze.
     */
    private fun showDonationDialog(fromAnnouncement: Boolean = false) {
        if (!alive() || donationDialogOpen) return
        donationDialogOpen = true
        // Opened from a blocking announcement, power stays
        // blocked behind this dialogue until it closes; the
        // standing flag rides recreation with the preserved
        // overlay, and process death simply ends the flow,
        // the announcement already dismissed for good.
        donationFromAnnouncementOpen = fromAnnouncement
        registerOverlay(OverlayKind.DONATION)
        val card = aboutDonationCard
        card?.stopGlow()
        val session = CenterPanelSession(
            stretchMenu = false,
            capAtSettingsHeight = true,
        )
        session.addOnDismissed {
            donationDialogOpen = false
            unregisterOverlay(OverlayKind.DONATION)
            if (aboutPanelOpen) card?.startGlow()
            if (!preservingOverlays && donationFromAnnouncementOpen) {
                donationFromAnnouncementOpen = false
                // The support flow is closed: power unblocks,
                // the next blocking announcement, if one
                // stands, takes its turn, else a waiting
                // update offer may land.
                refreshPendingBlockingAnnouncement()
                if (!offerBlockingAnnouncement()) {
                    offerPendingUpdate()
                }
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(TextView(this).startAligned().apply {
            text = L10n.t(
                "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation.",
            )
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
            setLineSpacing(0f, 1.25f)
        })
        val entries = Donations.validEntries()
        if (entries.isEmpty()) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(
                        palette.secondaryContainer,
                        palette.surfaceContainerLow,
                    ),
                ).apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius =
                        dp(DesignTokens.Radius.Card + 8).toFloat()
                    setStroke(dp(1), palette.outlineVariant)
                }
                setPadding(dp(18), dp(20), dp(18), dp(20))
            }
            empty.addView(
                ImageView(this).apply {
                    setImageResource(R.drawable.ic_favorite)
                    setColorFilter(palette.primary)
                    contentDescription = null
                },
                LinearLayout.LayoutParams(dp(36), dp(36)),
            )
            empty.addView(
                TextView(this).centerAligned().apply {
                    text = L10n.t("Donation addresses are coming soon.")
                    textSize = DesignTokens.Type.Body
                    typeface = rajdhaniSemiBold
                    setTextColor(palette.onSecondaryContainer)
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10) },
            )
            content.addView(empty, topMarginParams())
        } else {
            for (entry in entries) {
                content.addView(
                    donationEntryView(entry),
                    topMarginParams(),
                )
            }
            content.addView(
                TextView(this).startAligned().apply {
                    text = L10n.t(
                        "Check the network before sending. " +
                            "Crypto sent on the wrong network " +
                            "can be lost for good.",
                    )
                    textSize = DesignTokens.Type.Detail
                    setTextColor(palette.onSurfaceVariant)
                    setLineSpacing(0f, 1.25f)
                },
                topMarginParams(),
            )
        }
        finishCenterPanel(
            session, "Support Me", content, OverlayKind.DONATION,
        )
    }

    /**
     * One donation destination: coin and network exactly as
     * Donations names them (wallet words, never translated),
     * the address as selectable monospace text, and one copy
     * button. No QR code (user order 2026-12-21): the
     * address and the copy button are the whole card.
     */
    private fun donationEntryView(
        entry: DonationEntry,
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    palette.secondaryContainer,
                    palette.surfaceContainerLow,
                ),
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius =
                    dp(DesignTokens.Radius.Card + 8).toFloat()
                setStroke(dp(1), palette.outlineVariant)
            }
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(this).startAligned().apply {
                text = entry.coin
                textSize = DesignTokens.Type.Body
                typeface = rajdhaniBold
                setTextColor(palette.onSurface)
            },
            LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            ),
        )
        header.addView(TextView(this).centerAligned().apply {
            text = entry.network
            textSize = DesignTokens.Type.Detail
            typeface = rajdhaniSemiBold
            setTextColor(palette.onPrimaryContainer)
            background = rounded(
                palette.primaryContainer, DesignTokens.Radius.Full,
            )
            setPadding(dp(10), dp(4), dp(10), dp(4))
        })
        card.addView(header)
        card.addView(
            TextView(this).centerAlignedLtr().apply {
                text = entry.address
                // An address is left-to-right data even in the
                // Persian layout, and a long one wraps instead
                // of running off the card.
                breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
                textSize = DesignTokens.Type.Detail
                typeface = Typeface.MONOSPACE
                setTextColor(palette.onSurface)
                setTextIsSelectable(true)
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) },
        )
        val copyButton = Button(this).centerAligned().apply {
            text = L10n.t("Copy address")
            textSize = DesignTokens.Type.Body
            fitText(DesignTokens.Type.Body)
            typeface = rajdhaniBold
            isAllCaps = false
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            minWidth = 0
            setPadding(pctW(0.08f), 0, pctW(0.08f), 0)
            setTextColor(palette.onPrimary)
            val states = StateListDrawable()
            states.addState(
                intArrayOf(android.R.attr.state_pressed),
                rounded(palette.primaryPressed, DesignTokens.Radius.Full),
            )
            states.addState(
                intArrayOf(),
                rounded(palette.primary, DesignTokens.Radius.Full),
            )
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onPrimary)),
                states,
                rounded(palette.onPrimary, DesignTokens.Radius.Full),
            )
            setHapticClickListener {
                val clipboard = getSystemService(
                    Context.CLIPBOARD_SERVICE,
                ) as ClipboardManager
                clipboard.setPrimaryClip(
                    ClipData.newPlainText(
                        entry.coin + " " + entry.network,
                        entry.address,
                    ),
                )
                toast("Address copied")
            }
        }
        addPressScale(copyButton)
        card.addView(
            copyButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) },
        )
        return card
    }

    // ---------------------------------------------------------- updates, announcements, first run
    // Checks ride the tunnel when connected, direct only
    // while off or failed, bounded by UpdateCheckPolicy on a
    // background thread, so checking never jams the main
    // connect. Opening the app with no connection still
    // shows the dialogue when the direct road answers with
    // a newer version; when it cannot, because GitHub is
    // filtered direct in Iran or the engine started under
    // the check, exactly one retry rides the tunnel behind
    // live traffic once connected. No dialogue stacks over
    // an open panel uninvited: a found update waits pending
    // in the session store and lands when the panel closes,
    // across recreation too. The update dialogue is
    // bilingual by construction: subtitle sentences
    // translate separately and release notes select the app
    // language section, Persian RTL, version digits LTR.
    /** HWA checkManually adapted: always runs, always reports back in the row. */
    private fun checkForUpdates(subtitle: TextView) {
        if (updateChecking) return
        updateChecking = true
        subtitle.text = L10n.t("Checking...")
        Thread({
            val result = UpdateChecker.check(BuildConfig.VERSION_NAME)
            handler.post {
                updateChecking = false
                // Recreated while checking: status and the update
                // sheet land in the preserved store, and the new
                // activity's refresh opens the sheet over About.
                when (result) {
                    is UpdateCheckResult.Available -> {
                        UpdatePrefs.setNetworkOff(applicationContext, false)
                        // A manual answer ends the owed retry and
                        // supersedes any pending auto offer: the
                        // user is looking at this version now.
                        endUpdateRetry()
                        pendingUpdateOffer = null
                        updateStatus = "Version ${result.info.version} is available"
                        preservedUpdateInfo = result.info
                        if (OverlayKind.UPDATE !in preservedOverlayStack) {
                            preservedOverlayStack.add(OverlayKind.UPDATE)
                        }
                        if (!alive()) return@post
                        if (subtitle.isAttachedToWindow) subtitle.text = L10n.t(updateStatus ?: "")
                        showUpdateDialog(result.info)
                    }
                    UpdateCheckResult.UpToDate -> {
                        UpdatePrefs.setNetworkOff(applicationContext, false)
                        endUpdateRetry()
                        pendingUpdateOffer = null
                        updateStatus = "You have the latest version"
                        if (alive() && subtitle.isAttachedToWindow) {
                            subtitle.text = L10n.t(updateStatus ?: "")
                        }
                    }
                    is UpdateCheckResult.Failed -> {
                        // A manual failure arms nothing and spends
                        // nothing: an owed connected retry from
                        // the launch check still stands, and no
                        // failure writes the legacy network-off
                        // memory ever again.
                        updateStatus = result.message
                        if (alive() && subtitle.isAttachedToWindow) {
                            subtitle.text = L10n.t(result.message)
                        }
                    }
                }
            }
        }, "wayout-update-check").apply { isDaemon = true }.start()
    }

    /**
     * HWA maybeAutoCheck adapted: quiet launch check, once
     * per session, postponed version stays quiet. The legacy
     * network-off memory is passed to the policy only to be
     * ignored there: it must never gate this check again.
     */
    private fun maybeAutoUpdateCheck() {
        if (Engine.gamingBackgroundPaused()) return
        if (!UpdateCheckPolicy.shouldStartAutoCheck(
                autoCheck = UpdatePrefs.autoCheck(this),
                networkOff = UpdatePrefs.networkOff(this),
                alreadyStarted = updateAutoCheckStarted,
                checking = updateChecking,
            )
        ) return
        updateAutoCheckStarted = true
        runAutoUpdateCheck(isRetry = false)
    }

    /**
     * One auto check on its background thread, launch or the
     * one connected retry. Available and up to date end the
     * retry; a launch failure, refusal or abort arms it; a
     * retry failure ends it, because the retry was spent
     * before it ran and policy refuses to re-arm.
     */
    private fun runAutoUpdateCheck(isRetry: Boolean) {
        if (updateChecking) return
        updateChecking = true
        Thread({
            val result = UpdateChecker.check(BuildConfig.VERSION_NAME)
            handler.post {
                updateChecking = false
                when (result) {
                    is UpdateCheckResult.Available -> {
                        UpdatePrefs.setNetworkOff(applicationContext, false)
                        endUpdateRetry()
                        // Quiet means quiet: no sheet stacked
                        // over a panel the user already has
                        // open. The offer waits pending and
                        // lands when the panel closes, instead
                        // of being lost for the session.
                        pendingUpdateOffer = result.info
                        offerPendingUpdate()
                    }
                    UpdateCheckResult.UpToDate -> {
                        UpdatePrefs.setNetworkOff(applicationContext, false)
                        endUpdateRetry()
                        pendingUpdateOffer = null
                    }
                    is UpdateCheckResult.Failed -> {
                        if (UpdateCheckPolicy.shouldArmRetry(
                                autoCheck = UpdatePrefs.autoCheck(applicationContext),
                                checkFailed = !isRetry,
                                retryArmed = updateRetryArmed,
                                retrySpent = updateRetrySpent,
                            )
                        ) {
                            updateRetryArmed = true
                        }
                        // Already connected when the failure
                        // lands: the entering edge will not
                        // fire again, so stagger from here.
                        // Not connected: entering CONNECTED
                        // and the refresh driver schedule it.
                        scheduleUpdateRetryIfConnected()
                    }
                }
            }
        }, if (isRetry) "wayout-update-retry" else "wayout-update-auto")
            .apply { isDaemon = true }.start()
    }

    /** Success, up to date, a manual answer or Later ends the retry. */
    private fun endUpdateRetry() {
        updateRetryArmed = false
        updateRetrySpent = true
        // The session has its answer; a later toggle-on must
        // not spend another auto check beside it.
        updateAutoCheckStarted = true
    }

    /**
     * Set the one retry timer while connected, staggered
     * behind live traffic. Cheap flag reads first, so the
     * refresh driver can re-ask every beat: recreation, a
     * check collision or a dead activity's timer can delay
     * the retry, never duplicate or lose it.
     */
    private fun scheduleUpdateRetryIfConnected() {
        if (Engine.gamingBackgroundPaused()) return
        if (!updateRetryArmed || updateRetryScheduled ||
            Engine.phase != Engine.Phase.CONNECTED
        ) return
        if (!UpdateCheckPolicy.shouldScheduleRetry(
                autoCheck = UpdatePrefs.autoCheck(applicationContext),
                retryArmed = updateRetryArmed,
                retrySpent = updateRetrySpent,
                alreadyScheduled = updateRetryScheduled,
                checking = updateChecking,
                connected = true,
            )
        ) return
        updateRetryScheduled = true
        handler.postDelayed({
            updateRetryScheduled = false
            fireUpdateRetry()
        }, UpdateCheckPolicy.RETRY_DELAY_MS)
    }

    /**
     * Fire the owed retry on the tunnel road, or keep it
     * armed when the moment is wrong: switch turned off,
     * disconnected during the stagger, another check
     * running, no SOCKS standing yet, or this activity
     * already gone. Keeping it armed is not a loop: the
     * refresh driver re-schedules one timer, and the check
     * itself runs once, spent before it starts.
     */
    private fun fireUpdateRetry() {
        // Backgrounded is not the moment either: the retry
        // stays armed and the refresh driver re-schedules
        // it when the user returns to a connected screen.
        if (!alive() || !activityStarted) return
        if (!UpdateCheckPolicy.shouldFireRetry(
                autoCheck = UpdatePrefs.autoCheck(applicationContext),
                retryArmed = updateRetryArmed,
                retrySpent = updateRetrySpent,
                checking = updateChecking,
                connected = Engine.phase == Engine.Phase.CONNECTED,
                tunnelReady = CoreManager.isServingRunning() ||
                    AetherSupervisor.isRunning(),
            )
        ) return
        updateRetryArmed = false
        updateRetrySpent = true
        updateAutoCheckStarted = true
        runAutoUpdateCheck(isRetry = true)
    }

    /**
     * Offer the pending found update when the screen can
     * take it: activity started, no overlay open, version
     * not dismissed, switch still on. The refresh driver
     * re-asks on its standing beat, bounded by that beat
     * and silent while stopped, the announcement offer's
     * shape without a second polling timer. A dismissed
     * version clears the offer for good.
     */
    private fun offerPendingUpdate() {
        val info = pendingUpdateOffer ?: return
        if (!alive() || !activityStarted || updateDialogOpen) return
        // A blocking announcement, or the donation dialogue
        // it opened, holds the screen first; the offer waits
        // pending and lands after it resolves.
        if (announcementPowerBlocked()) return
        val dismissed = UpdatePrefs.dismissedVersion(applicationContext)
        if (dismissed == info.version) {
            pendingUpdateOffer = null
            return
        }
        if (!UpdateCheckPolicy.shouldShowUpdate(
                autoCheck = UpdatePrefs.autoCheck(applicationContext),
                version = info.version,
                dismissedVersion = dismissed,
                overlayOpen = preservedOverlayStack.isNotEmpty(),
                dialogOpen = updateDialogOpen,
            )
        ) return
        pendingUpdateOffer = null
        showUpdateDialog(info)
    }

    /**
     * Announcements (user order 2026-12-17): after connecting,
     * ask the repo file through the tunnel, throttled inside
     * Announcements, and show the next unseen plain one in a
     * dialogue like the welcome dialogue. Quiet means quiet,
     * the update check's rule: nothing stacks over a panel
     * the user has open. A waiting announcement retries while
     * this screen lives, so opening settings at the wrong
     * second delays it instead of losing it for the throttle
     * hour. The fetch also persists the file whole and
     * refreshes the standing blocking entry, which is never
     * shown over the session that fetched it: it meets the
     * user before a later connection, from the persisted
     * cache, with no fetch beside the tunnel.
     */
    private fun maybeCheckAnnouncements() {
        if (Engine.gamingBackgroundPaused()) return
        if (!alive() || announcementOpen || announcementChecking) return
        announcementChecking = true
        Thread({
            val next = Announcements.check(this, BuildConfig.VERSION_NAME)
            handler.post {
                announcementChecking = false
                refreshPendingBlockingAnnouncement()
                if (next != null) offerAnnouncement(next, attemptsLeft = 24)
            }
        }, "wayout-announcements").apply { isDaemon = true }.start()
    }

    /** Recompute the standing blocking entry from cache. */
    private fun refreshPendingBlockingAnnouncement() {
        pendingBlockingAnnouncement = Announcements.nextBlocking(
            this, BuildConfig.VERSION_NAME,
        )
    }

    /**
     * Power stands blocked while a blocking announcement is
     * unresolved, standing open, or its Support flow's
     * donation dialogue is open. Disconnect is never gated
     * by this: only starting a connection waits.
     */
    private fun announcementPowerBlocked(): Boolean =
        pendingBlockingAnnouncement != null || announcementOpen ||
            donationFromAnnouncementOpen

    /**
     * Show the standing blocking announcement before a
     * connection, one modal at a time: never over a restored
     * overlay, the first-run notice, the update dialogue or
     * any panel the user has open, whose dismissals re-offer
     * it, and the refresh beat re-asks while the screen
     * stands disconnected. At launch it shows even over a
     * live session returned to, so it resolves instead of
     * waiting behind a connection it was meant to precede;
     * later offers wait for a disconnected screen, so an
     * entry fetched while connected never stacks over that
     * session. True when the dialogue took the screen.
     */
    private fun offerBlockingAnnouncement(
        atLaunch: Boolean = false,
    ): Boolean {
        if (!alive() || !announcementLaunchReady ||
            announcementOpen || donationDialogOpen
        ) return false
        if (preservedOverlayStack.isNotEmpty()) return false
        if (!atLaunch && Engine.phase != Engine.Phase.OFF &&
            Engine.phase != Engine.Phase.FAILED
        ) return false
        refreshPendingBlockingAnnouncement()
        val entry = pendingBlockingAnnouncement ?: return false
        showAnnouncementDialog(entry)
        return announcementOpen
    }

    private fun offerAnnouncement(entry: Announcement, attemptsLeft: Int) {
        if (!alive() || announcementOpen) return
        if (preservedOverlayStack.isNotEmpty()) {
            // Held for the overlay-close re-offer as well as
            // the timed retries: a panel standing past the
            // retry budget must not lose the announcement.
            pendingPlainAnnouncement = entry
            if (attemptsLeft > 0) {
                handler.postDelayed(
                    { offerAnnouncement(entry, attemptsLeft - 1) }, 5_000,
                )
            }
            return
        }
        if (pendingPlainAnnouncement === entry) {
            pendingPlainAnnouncement = null
        }
        showAnnouncementDialog(entry)
    }

    /**
     * The announcement dialogue: a floating centered panel
     * like the settings menu, CenterPanelSession with the wrap
     * shape in both orientations, sheet motion tokens,
     * animators-off instant, scrim and back dismiss through
     * the panel road. Height is adjusted to the content, not
     * fixed: the panel grows to fit the whole message, caps
     * at the settings menu height for the window as it stands,
     * and only then does the content scroll, with the buttons
     * pinned below it. Even at the cap it stays a floating
     * window with scrim, margins and rounded corners, never
     * fullscreen and never a sheet. Every dismissal counts as
     * seen and is remembered, except the recreation teardown,
     * which restores the same dialogue through the preserved
     * overlay stack, scroll position included. Text is the
     * maintainer's words in the app language, never through
     * the translation table: it is already localized in the
     * file. The title and link label are plain text. The body
     * carries the release notes markdown-lite styling through
     * Announcements.bodyBlocks and the shared block renderer,
     * at body size and without the release note card, so the
     * dialogue keeps its own shape. A bare https address in
     * the body stays clickable, as it was before styling
     * existed (user order 2026-12-18: the channel link must be
     * clickable in the announcement too, not only on the
     * button). Tapping a body link opens it and leaves the
     * dialogue standing; the link button remains the
     * dismissing call to action.
     *
     * The panel background is the donation card's flowing
     * glow (user order 2026-12-21): the gradient travels
     * behind constant text, which therefore wears onPrimary
     * in every language and theme, the glow's own contrast
     * budget. It flows only while the dialogue stands
     * visible, freezes the moment dismissal begins, and
     * stands still with animators off, all through the
     * shared FlowingGlowController.
     *
     * An entry with dismiss_delay_seconds stands locked for
     * that many visible seconds (the support note asks for
     * five): the dismiss button disabled wearing the
     * countdown, the link button disabled, body links
     * answering nothing, and scrim and back refused by the
     * panel's dismiss gate. The remaining time lives
     * process-global beside the preserved announcement, so
     * rotation and recreation resume it where it stood,
     * never resetting or extending it, and time with the app
     * hidden does not count, so backgrounding cannot wait it
     * out. Process death loses the preserved dialogue with
     * it, and the entry, never dismissed, simply shows again
     * later with its full delay: no road around the wait.
     *
     * An action entry (action: donation) is blocking and
     * pre-connect: Support primary from the first second,
     * Not now secondary under the countdown, shown from the
     * persisted cache before the user connects, power held
     * on the main screen and the tile until it resolves.
     * Support marks it dismissed for good, closes this
     * dialogue and opens the donation dialogue modal with
     * power still held; closing that returns to the main
     * screen unblocked, and the announcement never returns.
     * It never stacks over the first-run notice, the update
     * dialogue or any open panel: those hold the screen
     * first and their dismissals offer it, and a waiting
     * update offer lands only after it resolves.
     */
    private fun announcementContentView(
        titleView: TextView,
        body: String,
        buttons: View,
        session: CenterPanelSession,
        linksEnabled: () -> Boolean,
    ): ScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(titleView)
        content.addView(
            markdownBlocksView(
                Announcements.bodyBlocks(body),
                textSize = DesignTokens.Type.Body,
                card = false,
                textColor = palette.onPrimary,
                accentColor = palette.onPrimary,
                codeColor = flowingGlowAlphaOf(palette.onPrimary, 0.22f),
                linksEnabled = linksEnabled,
            ),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )
        // Title and body scroll together once the panel
        // reaches the settings height, so a long title at a
        // large font scale can never squeeze the pinned
        // buttons off the panel. The scroll cap is what the
        // settings height leaves after the panel chrome, the
        // buttons margin and the buttons measured at their
        // real height in this window and font scale, so a
        // short message fits whole with no scroll and a long
        // one stops the panel exactly at the settings height.
        // Rotation recreates the dialogue and remeasures
        // against the new window; a split resize remeasures
        // against the window as it stands. Scroll position
        // survives recreation through preservedScrollY, like
        // the other preserved overlays.
        val scroll = object : ScrollView(this) {
            override fun onMeasure(
                widthMeasureSpec: Int,
                heightMeasureSpec: Int,
            ) {
                val innerWidth = MeasureSpec.getSize(widthMeasureSpec)
                    .takeIf { it > 0 }
                    ?: (minOf(
                        pctW(0.90f),
                        dp(DesignTokens.Component.MaxPanelWidthDp),
                    ) - 2 * dp(DesignTokens.Component.SheetPaddingDp))
                        .coerceAtLeast(0)
                buttons.measure(
                    MeasureSpec.makeMeasureSpec(
                        innerWidth, MeasureSpec.AT_MOST,
                    ),
                    MeasureSpec.makeMeasureSpec(
                        0, MeasureSpec.UNSPECIFIED,
                    ),
                )
                val cap = session.settingsHeightCapPx() -
                    session.chromeHeightPx() - pctH(0.014f) -
                    buttons.measuredHeight
                val available = if (
                    MeasureSpec.getMode(heightMeasureSpec) ==
                    MeasureSpec.UNSPECIFIED
                ) {
                    Int.MAX_VALUE
                } else {
                    MeasureSpec.getSize(heightMeasureSpec)
                }
                val capped = MeasureSpec.makeMeasureSpec(
                    minOf(cap, available).coerceAtLeast(0),
                    MeasureSpec.AT_MOST,
                )
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, 0, 0, dp(DesignTokens.Space.S2))
        }
        scroll.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        scroll.setOnScrollChangeListener { _, _, y, _, _ ->
            preservedScrollY[OverlayKind.ANNOUNCEMENT] = y
        }
        val restoredY = preservedScrollY[OverlayKind.ANNOUNCEMENT] ?: 0
        if (restoredY > 0) scroll.post { scroll.scrollTo(0, restoredY) }
        return scroll
    }

    private fun showAnnouncementDialog(entry: Announcement) {
        if (!alive() || announcementOpen) return
        announcementOpen = true
        // The dismiss delay's remaining time, process-global
        // beside the preserved announcement: a fresh entry
        // starts at its full delay, a recreation restore of
        // the same entry resumes what stood, never resetting
        // or extending it.
        if (preservedAnnouncement?.id != entry.id ||
            preservedAnnouncementDismissRemainingMs == null
        ) {
            preservedAnnouncementDismissRemainingMs =
                entry.dismissDelaySeconds * 1000L
        }
        preservedAnnouncement = entry
        registerOverlay(OverlayKind.ANNOUNCEMENT)
        val session = CenterPanelSession(
            stretchMenu = false,
            capAtSettingsHeight = true,
            flowingGlow = true,
        )
        var dismissLocked =
            (preservedAnnouncementDismissRemainingMs ?: 0L) > 0L
        // An action entry's primary button is the one intended
        // exit during the countdown: Support stands from the
        // first second, Not now waits. Plain entries keep Got
        // it, with the link button primary when one stands.
        val isDonationAction =
            entry.action == Announcements.ACTION_DONATION
        var supportChosen = false
        // Scrim, back and dismissal all leave through
        // dismiss(), so the gate locks every bypass at once.
        // Body links and the link button check the same flag
        // below; Support lifts it deliberately, as the exit
        // the countdown exists to point at.
        session.dismissGate = { dismissLocked }
        var countdownTick: Runnable? = null
        session.addOnDismissStarted {
            countdownTick?.let { handler.removeCallbacks(it) }
        }
        session.addOnDismissed {
            announcementOpen = false
            if (!preservingOverlays) {
                AnnouncementPrefs.markDismissed(applicationContext, entry.id)
                unregisterOverlay(OverlayKind.ANNOUNCEMENT)
                preservedAnnouncement = null
                preservedAnnouncementDismissRemainingMs = null
                refreshPendingBlockingAnnouncement()
                // One modal at a time, after the closing motion
                // has room to finish: Support opens the
                // donation dialogue with power still blocked
                // behind it, another blocking entry takes its
                // turn, a plain entry drains only over a live
                // connection (its own road), else a waiting
                // update offer may land.
                handler.postDelayed({
                    when {
                        supportChosen -> {
                            preservedAnnouncementSupportChosen = false
                            showDonationDialog(
                                fromAnnouncement = true,
                            )
                        }
                        pendingBlockingAnnouncement != null ->
                            offerBlockingAnnouncement()
                        Engine.phase == Engine.Phase.CONNECTED -> {
                            val next = Announcements.nextFromCache(
                                this, BuildConfig.VERSION_NAME,
                            )
                            if (next != null) {
                                offerAnnouncement(next, attemptsLeft = 24)
                            } else {
                                offerPendingUpdate()
                            }
                        }
                        else -> offerPendingUpdate()
                    }
                }, osScaledMs(DesignTokens.Motion.SheetExitMs))
            }
        }
        val panel = session.panel
        val title = entry.title(L10n.language).ifEmpty { L10n.t("Announcement") }
        val titleView = TextView(this).startAligned().apply {
            // A remote title never passed L10n: its Latin
            // tokens ride isolates in a Persian title, the
            // same road every local string takes.
            text = if (L10n.isFa) {
                BidiPolicy.isolateLatinRuns(title)
            } else {
                title
            }
            textSize = DesignTokens.Type.SheetTitle
            typeface = rajdhaniBold
            // On the flowing glow, onPrimary is the readable
            // color in every theme; the surface text colors
            // would vanish into the gradient.
            setTextColor(palette.onPrimary)
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        // Buttons on the glow: the filled call to action wears
        // onPrimary with onSurface text, readable on the flow
        // in light and dark alike, where a primary fill would
        // melt into the gradient behind it. The secondary
        // button is an onPrimary outline with onPrimary text.
        fun filledOnGlow(): RippleDrawable {
            val states = StateListDrawable()
            states.addState(
                intArrayOf(android.R.attr.state_pressed),
                rounded(
                    flowingGlowAlphaOf(palette.onPrimary, 0.82f),
                    DesignTokens.Radius.Full,
                ),
            )
            states.addState(
                intArrayOf(),
                rounded(palette.onPrimary, DesignTokens.Radius.Full),
            )
            return RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
                states,
                rounded(palette.onPrimary, DesignTokens.Radius.Full),
            )
        }
        val dismissLabel =
            L10n.t(if (isDonationAction) "Not now" else "Got it")
        val hasPrimary = isDonationAction || entry.linkUrl.isNotEmpty()
        val gotItButton = Button(this).centerAligned().apply {
            text = dismissLabel
            textSize = DesignTokens.Type.Body
            fitText(DesignTokens.Type.Body)
            typeface = rajdhaniBold
            isAllCaps = false
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            minWidth = 0
            setPadding(pctW(0.08f), 0, pctW(0.08f), 0)
            if (!hasPrimary) {
                setTextColor(palette.onSurface)
                background = filledOnGlow()
            } else {
                setTextColor(palette.onPrimary)
                background = RippleDrawable(
                    ColorStateList.valueOf(rippleOf(palette.onPrimary)),
                    rounded(
                        Color.TRANSPARENT, DesignTokens.Radius.Full,
                        flowingGlowAlphaOf(palette.onPrimary, 0.55f),
                    ),
                    rounded(Color.WHITE, DesignTokens.Radius.Full),
                )
            }
            setHapticClickListener { if (!dismissLocked) session.dismiss() }
        }
        addPressScale(gotItButton)
        buttons.addView(
            gotItButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        var linkButton: Button? = null
        if (hasPrimary) {
            val button = Button(this).centerAligned().apply {
                text = if (isDonationAction) {
                    L10n.t("Support")
                } else {
                    entry.linkLabel(L10n.language)
                        .ifEmpty { L10n.t("Open link") }
                }
                textSize = DesignTokens.Type.Body
                fitText(DesignTokens.Type.Body)
                typeface = rajdhaniBold
                isAllCaps = false
                setTextColor(palette.onSurface)
                minHeight = dp(DesignTokens.Component.MinTouchDp)
                minWidth = 0
                setPadding(pctW(0.04f), 0, pctW(0.04f), 0)
                background = filledOnGlow()
                setHapticClickListener {
                    if (isDonationAction) {
                        // Support resolves the announcement for
                        // good, marked dismissed before the
                        // closing motion so process death inside
                        // it cannot resurrect the entry, then
                        // the donation dialogue opens from the
                        // dismissal road with power still
                        // blocked behind it.
                        supportChosen = true
                        preservedAnnouncementSupportChosen = true
                        // Power stays held through the closing
                        // motion and the gap before the donation
                        // dialogue opens, not just behind it.
                        donationFromAnnouncementOpen = true
                        AnnouncementPrefs.markDismissed(
                            applicationContext, entry.id,
                        )
                        dismissLocked = false
                        session.dismiss()
                    } else if (!dismissLocked) {
                        openExternal(entry.linkUrl)
                        session.dismiss()
                    }
                }
            }
            linkButton = button
            addPressScale(button)
            buttons.addView(
                button,
                LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                ).apply { marginStart = dp(DesignTokens.Space.S2) },
            )
        }
        // The lock's face: the dismiss button (Not now on an
        // action entry, Got it on a plain one) disabled
        // wearing the seconds left, the link button disabled
        // beside it, Support standing enabled throughout.
        // The countdown text keeps full contrast; the disabled
        // state reads from the number itself and the missing
        // ripple. Accessibility hears the wait once, then the
        // dismiss label when the lock lifts, through the
        // button's live region and description.
        fun applyDismissLock() {
            val remainingMs =
                preservedAnnouncementDismissRemainingMs ?: 0L
            dismissLocked = remainingMs > 0L
            gotItButton.isEnabled = !dismissLocked
            if (!isDonationAction) {
                linkButton?.isEnabled = !dismissLocked
            }
            if (dismissLocked) {
                val seconds =
                    Announcements.dismissCountdownSeconds(remainingMs)
                gotItButton.text = L10n.isolateRtl(dismissLabel + " · " + seconds)
                gotItButton.contentDescription =
                    L10n.t("Please wait a few seconds")
            } else {
                gotItButton.text = dismissLabel
                gotItButton.contentDescription = null
            }
        }
        applyDismissLock()
        // Content first, buttons pinned below it outside the
        // scroll: the panel grows with the message to the
        // settings height, then the content scrolls and the
        // buttons stay.
        panel.addView(
            announcementContentView(
                titleView,
                entry.body(L10n.language),
                buttons,
                session,
                linksEnabled = { !dismissLocked },
            ),
        )
        panel.addView(buttons, topMarginParams())
        if (!session.show()) {
            announcementOpen = false
            unregisterOverlay(OverlayKind.ANNOUNCEMENT)
            preservedAnnouncement = null
            preservedAnnouncementDismissRemainingMs = null
            refreshPendingBlockingAnnouncement()
            return
        }
        if (dismissLocked) {
            gotItButton.accessibilityLiveRegion =
                View.ACCESSIBILITY_LIVE_REGION_POLITE
            gotItButton.announceForAccessibility(
                L10n.t("Please wait a few seconds"),
            )
            // Only visible time counts: each tick charges the
            // elapsed span only while the activity stands
            // started, so hiding the app pauses the countdown
            // instead of waiting it out, and the remaining
            // time written back process-global is what a
            // recreation restore resumes from.
            var lastTickMs = android.os.SystemClock.elapsedRealtime()
            var shownSeconds = Announcements.dismissCountdownSeconds(
                preservedAnnouncementDismissRemainingMs ?: 0L,
            )
            val tick = object : Runnable {
                override fun run() {
                    if (session.isDismissed || !alive()) return
                    val nowMs =
                        android.os.SystemClock.elapsedRealtime()
                    val remainingMs = Announcements.tickDismissRemaining(
                        preservedAnnouncementDismissRemainingMs ?: 0L,
                        nowMs - lastTickMs,
                        visible = activityStarted,
                    )
                    lastTickMs = nowMs
                    preservedAnnouncementDismissRemainingMs = remainingMs
                    if (remainingMs <= 0L) {
                        applyDismissLock()
                        gotItButton.announceForAccessibility(
                            dismissLabel,
                        )
                        return
                    }
                    val seconds =
                        Announcements.dismissCountdownSeconds(remainingMs)
                    if (seconds != shownSeconds) {
                        shownSeconds = seconds
                        applyDismissLock()
                    }
                    handler.postDelayed(this, 200L)
                }
            }
            countdownTick = tick
            handler.postDelayed(tick, 200L)
        }
    }

    /**
     * The first-run notice (user order 2026-12-15): one centered
     * dialogue on the very first run, concise and obvious, in the
     * app's language. It says the first tries can take longer
     * because the app tests every way to find a way out and then
     * downloads the config list and routing rules through the
     * tunnel, and that one or two slow or failed first tries are
     * normal. Shown once ever: the flag is written the moment the
     * panel actually opens, so recreation or a language switch
     * never repeats it, and a failed open retries next launch.
     * An existing install meeting this version sees it once too,
     * which is the same first run of the notice itself. The one
     * button wears the filled primary shape (Download, Start
     * Test) and sits centered, palette colors in every theme,
     * rajdhaniBold carrying Vazirmatn in Persian. Scrim and back
     * dismiss through the panel's own road, same as settings.
     */
    private fun maybeShowFirstRunNotice(forceRestore: Boolean = false) {
        if (!alive() || firstRunNoticeOpen) return
        val prefs = getSharedPreferences("wayout_prefs", Context.MODE_PRIVATE)
        if (!forceRestore &&
            prefs.safeBoolean("first_run_notice_shown", false)
        ) return
        firstRunNoticeOpen = true
        registerOverlay(OverlayKind.FIRST_RUN)
        val session = CenterPanelSession(stretchMenu = false)
        session.addOnDismissed {
            firstRunNoticeOpen = false
            unregisterOverlay(OverlayKind.FIRST_RUN)
            if (!preservingOverlays) offerBlockingAnnouncement()
        }
        val panel = session.panel
        panel.addView(sheetTitle("First connection"))
        panel.addView(cappedDialogScroll(TextView(this).startAligned().apply {
            text = L10n.t(
                "The first tries can take longer. WayOut tests every way " +
                    "to find a way out, then downloads the config list and " +
                    "routing rules through the tunnel. One or two slow or " +
                    "failed first tries are normal.",
            )
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(8), 0, 0)
        }))
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val gotItButton = Button(this).centerAligned().apply {
            text = L10n.t("Got it")
            textSize = DesignTokens.Type.Body
            fitText(DesignTokens.Type.Body)
            typeface = rajdhaniBold
            isAllCaps = false
            setTextColor(palette.onPrimary)
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            minWidth = 0
            setPadding(pctW(0.08f), 0, pctW(0.08f), 0)
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
            states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onPrimary)),
                states,
                rounded(palette.onPrimary, DesignTokens.Radius.Full),
            )
            setHapticClickListener { session.dismiss() }
        }
        addPressScale(gotItButton)
        buttons.addView(
            gotItButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        panel.addView(buttons, topMarginParams())
        if (session.show()) {
            prefs.edit().putBoolean("first_run_notice_shown", true).apply()
        } else {
            firstRunNoticeOpen = false
            unregisterOverlay(OverlayKind.FIRST_RUN)
        }
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        if (!alive() || updateDialogOpen) return
        updateDialogOpen = true
        preservedUpdateInfo = info
        registerOverlay(OverlayKind.UPDATE)
        val session = SheetSession(
            DesignTokens.Component.SheetDefaultFraction,
            DesignTokens.Component.SheetFullscreenFraction,
        )
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Title with the new version riding as an accent chip,
        // so the eye lands on what is new before the notes.
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(sheetTitle("Update available"))
        titleRow.addView(
            TextView(this).centerAlignedLtr().apply {
                text = "v${info.version}"
                textSize = DesignTokens.Type.Detail
                typeface = rajdhaniBold
                setTextColor(palette.onPrimaryContainer)
                background = rounded(palette.primaryContainer, DesignTokens.Radius.Full)
                setPadding(dp(12), dp(4), dp(12), dp(4))
                // A version number reads left to right even
                // inside the Persian dialogue.
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(DesignTokens.Space.S2) },
        )
        content.addView(titleRow)
        content.addView(TextView(this).startAligned().apply {
            // Each sentence translated on its own road, or the
            // Persian dialogue reads this line in English.
            text = L10n.updateSubtitle(info.version, BuildConfig.VERSION_NAME)
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(8), 0, 0)
        })
        // No card for a note with nothing in it: headings
        // alone, blank sections or a lone rule parse to no
        // blocks, and an empty padded card is not a note.
        val noteBlocks = ReleaseNotes.parse(
            ReleaseNotes.select(info.notes, L10n.language),
        )
        if (noteBlocks.isNotEmpty()) {
            content.addView(
                markdownBlocksView(
                    noteBlocks,
                    textSize = DesignTokens.Type.Detail,
                    card = true,
                ),
                topMarginParams(),
            )
        }
        // The pair rides pinned in the sheet footer, outside
        // the scroll, so Later and Download stay reachable
        // however long the notes run. In the app's own button
        // language, the same shapes the rest of the app wears:
        // Later is the tonal secondaryContainer button (Next
        // exit's shape), Download is the filled primary button
        // (Start Test, Check now). Palette colors carry every
        // theme; rajdhaniBold carries Vazirmatn in Persian, so
        // both languages stay themed. Equal weights share the
        // footer width, so a narrow split window squeezes
        // both buttons instead of clipping one off the edge,
        // and each keeps the full 48dp touch height.
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val laterButton = Button(this).centerAligned().apply {
            text = L10n.t("Later")
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            isAllCaps = false
            setTextColor(palette.onSecondaryContainer)
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            minWidth = 0
            fitText(DesignTokens.Type.Body)
            setPadding(dp(8), 0, dp(8), 0)
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSecondaryContainer)),
                rounded(palette.secondaryContainer, DesignTokens.Radius.Full, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Full),
            )
            setHapticClickListener {
                UpdatePrefs.setDismissedVersion(this@MainActivity, info.version)
                // Later is an answer: no owed retry and no
                // pending offer may resurrect this version
                // later in the session.
                endUpdateRetry()
                pendingUpdateOffer = null
                session.dismiss()
            }
        }
        addPressScale(laterButton)
        buttons.addView(
            laterButton,
            LinearLayout.LayoutParams(
                0, dp(DesignTokens.Component.MinTouchDp), 1f,
            ),
        )
        val downloadButton = Button(this).centerAligned().apply {
            text = L10n.t(if (info.apkUrl.isNotEmpty()) "Download" else "Open release")
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            isAllCaps = false
            setTextColor(palette.onPrimary)
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            minWidth = 0
            fitText(DesignTokens.Type.Body)
            setPadding(dp(8), 0, dp(8), 0)
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
            states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onPrimary)),
                states,
                rounded(palette.onPrimary, DesignTokens.Radius.Full),
            )
            setHapticClickListener {
                openExternal(info.apkUrl.ifEmpty { info.releaseUrl })
                session.dismiss()
            }
        }
        addPressScale(downloadButton)
        buttons.addView(
            downloadButton,
            LinearLayout.LayoutParams(
                0, dp(DesignTokens.Component.MinTouchDp), 1f,
            ).apply { marginStart = dp(DesignTokens.Space.S2) },
        )
        session.addOnDismissed {
            updateDialogOpen = false
            unregisterOverlay(OverlayKind.UPDATE)
            if (!preservingOverlays) offerBlockingAnnouncement()
        }
        finishSheet(session, content, OverlayKind.UPDATE, footer = buttons)
    }

    /**
     * Markdown-lite blocks, styled by the app: real headings,
     * bullets with accent dots, numbered rows, bold, italic,
     * code and tappable https links. No raw dash or hash ever
     * reaches the eye. One renderer serves both readers. The
     * release note (user order, 2026-12-19) passes [card] at
     * detail size: the blocks sit in the palette card inside
     * the update sheet, headings rise above the text, and
     * long notes scroll with the sheet. The announcement
     * passes no card at body size: the blocks sit straight in
     * its centered dialogue, headings stay at body size under
     * the plain dialogue title, and the body scrolls inside
     * the dialogue. rajdhaniBold carries Vazirmatn in Persian,
     * and the whole block stack flips direction with the
     * language. The caller parses first; the update dialogue
     * only builds the card when a block exists, so a blank
     * note shows no empty card. The announcement stands on
     * the flowing glow, so it passes onPrimary for text and
     * accent alike (the link underline still marks a link,
     * and the contrast budget is the glow's own) with a
     * translucent onPrimary code chip; the release note keeps
     * the surface colors. While an announcement's dismiss
     * delay runs, its body links answer nothing: linksEnabled
     * is consulted at tap time, never baked in at build time.
     */
    private fun markdownBlocksView(
        blocks: List<ReleaseNotes.Block>,
        textSize: Float,
        card: Boolean,
        textColor: Int = palette.onSurface,
        accentColor: Int = palette.primary,
        codeColor: Int = palette.surfaceContainerHigh,
        linksEnabled: () -> Boolean = { true },
    ): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (card) {
                background = rounded(
                    palette.surfaceContainerLow,
                    DesignTokens.Radius.Card,
                    palette.outlineVariant,
                )
                val pad = dp(DesignTokens.Component.CardPaddingDp)
                setPadding(pad, pad, pad, pad)
            }
            layoutDirection = if (L10n.isFa) {
                View.LAYOUT_DIRECTION_RTL
            } else {
                View.LAYOUT_DIRECTION_LTR
            }
        }
        val lineSpacing = if (card) 1.3f else 1.25f
        var first = true
        for (block in blocks) {
            val view: View = when (block) {
                is ReleaseNotes.Block.Heading -> TextView(this).startAligned().apply {
                    text = markdownSegments(
                        block.segments, accentColor, codeColor,
                        linksEnabled,
                    )
                    this.textSize = when {
                        !card -> textSize
                        block.level <= 2 -> DesignTokens.Type.SheetTitle
                        else -> DesignTokens.Type.Status
                    }
                    typeface = rajdhaniBold
                    setTextColor(accentColor)
                    setLinkTextColor(accentColor)
                    movementMethod = LinkMovementMethod.getInstance()
                    highlightColor = Color.TRANSPARENT
                }
                is ReleaseNotes.Block.Bullet -> markdownRow(
                    marker = "●",
                    markerSize = 8f,
                    depth = block.depth,
                    segments = block.segments,
                    textSize = textSize,
                    lineSpacing = lineSpacing,
                    textColor = textColor,
                    accentColor = accentColor,
                    codeColor = codeColor,
                    linksEnabled = linksEnabled,
                )
                is ReleaseNotes.Block.Numbered -> markdownRow(
                    marker = "${block.number}.",
                    markerSize = textSize,
                    depth = 0,
                    segments = block.segments,
                    textSize = textSize,
                    lineSpacing = lineSpacing,
                    textColor = textColor,
                    accentColor = accentColor,
                    codeColor = codeColor,
                    linksEnabled = linksEnabled,
                )
                is ReleaseNotes.Block.Paragraph -> TextView(this).startAligned().apply {
                    text = markdownSegments(
                        block.segments, accentColor, codeColor,
                        linksEnabled,
                    )
                    this.textSize = textSize
                    setTextColor(textColor)
                    setLinkTextColor(accentColor)
                    setLineSpacing(0f, lineSpacing)
                    movementMethod = LinkMovementMethod.getInstance()
                    highlightColor = Color.TRANSPARENT
                }
            }
            container.addView(
                view,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (!first) topMargin = dp(if (card) 10 else 8)
                },
            )
            first = false
        }
        return container
    }

    /** One bullet or numbered row: accent marker, hanging text. */
    private fun markdownRow(
        marker: String,
        markerSize: Float,
        depth: Int,
        segments: List<ReleaseNotes.Segment>,
        textSize: Float,
        lineSpacing: Float,
        textColor: Int = palette.onSurface,
        accentColor: Int = palette.primary,
        codeColor: Int = palette.surfaceContainerHigh,
        linksEnabled: () -> Boolean = { true },
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        row.addView(TextView(this).centerAligned(Gravity.TOP).apply {
            text = marker
            this.textSize = markerSize
            typeface = rajdhaniBold
            setTextColor(accentColor)
            // Sit on the first text line, not above it.
            setPadding(0, dp(3), 0, 0)
        }, LinearLayout.LayoutParams(dp(20), LinearLayout.LayoutParams.WRAP_CONTENT))
        row.addView(
            TextView(this).startAligned().apply {
                text = markdownSegments(
                    segments, accentColor, codeColor, linksEnabled,
                )
                this.textSize = textSize
                setTextColor(textColor)
                setLinkTextColor(accentColor)
                setLineSpacing(0f, lineSpacing)
                movementMethod = LinkMovementMethod.getInstance()
                highlightColor = Color.TRANSPARENT
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(depth * 16) },
        )
        return row
    }

    /** Inline segments to spans: bold, italic, code chip, https link. */
    private fun markdownSegments(
        segments: List<ReleaseNotes.Segment>,
        accentColor: Int = palette.primary,
        codeColor: Int = palette.surfaceContainerHigh,
        linksEnabled: () -> Boolean = { true },
    ): CharSequence {
        val out = SpannableStringBuilder()
        // Persian release notes and announcements carry
        // English tokens, versions and URLs: prose
        // segments isolate their Latin runs, code and
        // link labels ride as whole units, so punctuation
        // and reading order stay logical (BidiPolicy).
        fun prose(text: String): String =
            if (L10n.isFa) BidiPolicy.isolateLatinRuns(text) else text
        for (segment in segments) {
            val start = out.length
            when (segment) {
                is ReleaseNotes.Segment.Text -> out.append(prose(segment.text))
                is ReleaseNotes.Segment.Bold -> {
                    out.append(prose(segment.text))
                    out.setSpan(
                        StyleSpan(Typeface.BOLD), start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                is ReleaseNotes.Segment.Italic -> {
                    out.append(prose(segment.text))
                    out.setSpan(
                        StyleSpan(Typeface.ITALIC), start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                is ReleaseNotes.Segment.Code -> {
                    out.append(L10n.isolate(segment.text))
                    out.setSpan(
                        TypefaceSpan("monospace"), start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    out.setSpan(
                        BackgroundColorSpan(codeColor),
                        start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                is ReleaseNotes.Segment.Link -> {
                    out.append(L10n.isolate(segment.label))
                    out.setSpan(
                        object : ClickableSpan() {
                            override fun onClick(widget: View) {
                                // A locked announcement (its
                                // dismiss delay still running)
                                // opens nothing from its body.
                                if (linksEnabled()) {
                                    openExternal(segment.url)
                                }
                            }

                            override fun updateDrawState(ds: TextPaint) {
                                ds.color = accentColor
                                ds.isUnderlineText = true
                            }
                        },
                        start, out.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
            }
        }
        return out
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
            contentDescription = L10n.t(description)
            setPadding(layoutDp(12), layoutDp(12), layoutDp(12), layoutDp(12))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSurface)),
                null,
                rounded(Color.WHITE, DesignTokens.Radius.Full),
            )
            setHapticClickListener { onClick() }
        }
        addPressScale(button)
        return button
    }

    /**
     * PattNG QRCodeDecoder.createQRCode copy: ZXing QRCodeWriter,
     * UTF-8 hint, black on white pixels.
     */
    private fun createQrBitmap(text: String, size: Int = 512): android.graphics.Bitmap? =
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
        setOnCheckedChangeListener { _, isChecked ->
            playMainHaptic()
            onChange(isChecked)
        }
    }

    /** One settings row: a label taking the row's width, a switch at its right. The routing row's shape. */
    private fun switchRow(label: String, switch: Switch): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
        }
        row.addView(
            TextView(this).startAligned(Gravity.CENTER_VERTICAL).apply {
                text = L10n.t(label)
                // Logical start beside the switch in
                // every script, the selectorLabel road:
                // a Latin-carrying label must not align
                // by its first strong character.
                textSize = DesignTokens.Type.Body
                setTextColor(palette.onSurface)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        switch.contentDescription = L10n.t(label)
        row.contentDescription = L10n.t(label)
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
        if (settingsPanelOpen) return
        settingsPanelOpen = true
        registerOverlay(OverlayKind.SETTINGS)
        val session = CenterPanelSession()
        session.addOnDismissed {
            settingsPanelOpen = false
            cancelBatteryRechecks()
            batteryEntry = null
            gpsStandingRefresh = null
            unregisterOverlay(OverlayKind.SETTINGS)
        }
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
                if (session.stretchedToTop &&
                    MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
                ) {
                    // Stretched landscape menu: the scroll fills
                    // the panel under the fixed header.
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    return
                }
                // The header (title, X, tick) and panel chrome
                // keep their room in landscape and split screen:
                // the scroll takes what is left of a 94 percent
                // panel, so the tick is always on screen.
                val cap = minOf(
                    pctH(DesignTokens.Component.SheetMaxFraction),
                    (pctH(0.94f) - dp(120)).coerceAtLeast(dp(96)),
                    // The room the panel actually left, keyboard
                    // included: a cap past it clipped the scroll
                    // viewport under the panel edge.
                    if (MeasureSpec.getMode(heightMeasureSpec) ==
                        MeasureSpec.UNSPECIFIED
                    ) {
                        Int.MAX_VALUE
                    } else {
                        MeasureSpec.getSize(heightMeasureSpec)
                    },
                )
                val capped = MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, 0, 0, dp(DesignTokens.Space.S2))
        }
        panel.setPadding(panel.paddingLeft, panel.paddingTop, panel.paddingRight, 0)
        scroll.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        if (session.stretchedToTop) {
            panel.addView(
                scroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
                ),
            )
        } else {
            panel.addView(scroll)
        }
        var currentContent: View = content
        var swapping = false
        var swapGen = 0
        var pendingSwap: View? = null
        fun swapContent(next: View) {
            if (next === currentContent && !swapping) return
            if (swapping) {
                // Latest request wins; it runs when the current
                // fade lands instead of being dropped.
                pendingSwap = next
                return
            }
            val old = currentContent
            currentContent = next
            val gen = ++swapGen
            if (!ValueAnimator.areAnimatorsEnabled()) {
                scroll.removeView(old)
                if (next.parent != null) (next.parent as? android.view.ViewGroup)?.removeView(next)
                scroll.addView(next)
                scroll.scrollTo(0, 0)
                old.alpha = 1f
                next.alpha = 1f
                return
            }
            swapping = true
            old.animate().cancel()
            next.animate().cancel()
            // One fade token in total: half fading the old
            // content out, half fading the new in.
            old.animate().alpha(0f)
                .setDuration(DesignTokens.Motion.FadeMs / 2)
                .setInterpolator(DesignTokens.Motion.standardDecelerate())
                .withEndAction {
                    if (gen != swapGen) return@withEndAction
                    if (session.isDismissed) {
                        swapping = false
                        old.alpha = 1f
                        return@withEndAction
                    }
                    scroll.removeView(old)
                    old.alpha = 1f
                    if (next.parent != null) {
                        (next.parent as? android.view.ViewGroup)?.removeView(next)
                    }
                    next.alpha = 0f
                    scroll.addView(next)
                    scroll.scrollTo(0, 0)
                    next.animate().alpha(1f)
                        .setDuration(DesignTokens.Motion.FadeMs / 2)
                        .setInterpolator(DesignTokens.Motion.standardDecelerate())
                        .withEndAction {
                            if (gen != swapGen) return@withEndAction
                            swapping = false
                            next.alpha = 1f
                            val pending = pendingSwap
                            pendingSwap = null
                            if (pending != null && pending !== currentContent &&
                                !session.isDismissed
                            ) {
                                swapContent(pending)
                            }
                        }
                        .start()
                }
                .start()
        }
        // The staged settings: copies of the saved values, taken as
        // the panel opens. Every control below mutates these and only
        // these; the header's tick is the single write back.
        val restoredSettings = preservedSettings
        var stagedLanguage = restoredSettings?.language ?: L10n.language
        var stagedRoutingEnabled = restoredSettings?.routingEnabled
            ?: Engine.routingEnabled(this@MainActivity)
        var stagedBypassLan = restoredSettings?.bypassLan
            ?: Engine.bypassLan(this@MainActivity)
        var stagedVpnMode = restoredSettings?.vpnMode
            ?: Engine.isVpnMode(this@MainActivity)
        var stagedKillSwitch = restoredSettings?.killSwitch
            ?: Engine.killSwitch(this@MainActivity)
        var stagedLanSharing = restoredSettings?.lanSharing
            ?: Engine.lanSharing(this@MainActivity)
        var stagedLanAuth = restoredSettings?.lanAuth
            ?: Engine.lanAuthEnabled(this@MainActivity)
        var stagedLanUsername = restoredSettings?.lanUsername
            ?: Engine.lanUsername(this@MainActivity)
        var stagedLanPassword = restoredSettings?.lanPassword
            ?: Engine.lanPassword(this@MainActivity)
        var stagedLanPort = restoredSettings?.lanPort
            ?: Engine.lanPort(this@MainActivity).toString()
        var stagedTheme = restoredSettings?.theme
            ?: DesignTokens.themeModeById(Engine.appThemeId(this@MainActivity))
        var stagedPureBlack = restoredSettings?.pureBlack
            ?: Engine.pureBlack(this@MainActivity)
        var stagedAccent = restoredSettings?.accent
            ?: DesignTokens.accentById(Engine.appAccentId(this@MainActivity))
        var refreshAccentSwatchesHook: () -> Unit = {}
        var stagedGeoSource = restoredSettings?.geoSource
            ?: Engine.geoSource(this@MainActivity)
        var stagedManualBypass = restoredSettings?.manualBypass
            ?: Engine.manualBypass(this@MainActivity)
        var stagedPerAppEnabled = restoredSettings?.perAppEnabled
            ?: Engine.perAppEnabled(this@MainActivity)
        var stagedPerAppBypass = restoredSettings?.perAppBypass
            ?: Engine.perAppBypass(this@MainActivity)
        val stagedPerAppSet = restoredSettings?.perAppSet?.toMutableSet()
            ?: Engine.perAppSet(this@MainActivity).toMutableSet()
        var stagedGpsEnabled = restoredSettings?.gpsEnabled
            ?: Engine.gpsEnabled(this@MainActivity)
        var currentSubpage: String? = restoredSettings?.subpage
        // The installed app list, loaded once per panel on a background
        // thread and cached here for the panel's lifetime.
        var cachedApps: List<AppEntry>? = null
        var appsLoading = false
        var appListViewCache: LinearLayout? = null
        // The picker query survives leaving and re-entering the app
        // list inside one settings visit.
        var appSearchQuery = restoredSettings?.appSearchQuery ?: ""
        // The Apps row's state line, created now and placed by the
        // split tunneling section below; the app list keeps it current.
        val appsStateView = TextView(this).startAligned().apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
        }
        fun updateAppsState() {
            val count = stagedPerAppSet.size
            appsStateView.text = L10n.t(if (count == 0) "No apps selected" else "$count selected")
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
            // One picker view per settings visit: re-entering it
            // must not rebuild rows or start a second app load.
            appListViewCache?.let { return it }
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
                contentDescription = L10n.t("Back to settings")
                setHapticClickListener {
                    updateAppsState()
                    currentSubpage = null
                    swapContent(content)
                }
            }
            addPressScale(backRow)
            val backIcon = ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_back)
                if (L10n.isFa) {
                    scaleX = -1f
                }
                setColorFilter(palette.onSurface)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            backRow.addView(backIcon, LinearLayout.LayoutParams(dp(24), dp(24)))
            backRow.addView(TextView(this@MainActivity).startAligned().apply {
                text = L10n.t("Settings")
                textSize = DesignTokens.Type.Body
                setTextColor(palette.onSurface)
                setPaddingRelative(dp(DesignTokens.Space.S1), 0, 0, 0)
            })
            root.addView(backRow)
            // One scroll only: the settings panel's own. The old
            // inner ScrollView fought it for every drag. Rows render
            // in pages instead of all at once: hundreds of eager
            // rows with icons made opening the picker a hitch, and
            // most are never scrolled to.
            val rowsBox = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            var sortedApps: List<AppEntry> = emptyList()
            var shownCount = 0
            val pageSize = 50
            fun matchingApps(): List<AppEntry> {
                val query = appSearchQuery.trim()
                if (query.isEmpty()) return sortedApps
                return sortedApps.filter {
                    it.label.contains(query, ignoreCase = true) ||
                        it.packageName.contains(query, ignoreCase = true)
                }
            }
            fun appRow(entry: AppEntry): LinearLayout {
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
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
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
                    setPaddingRelative(dp(DesignTokens.Space.S2), 0, 0, 0)
                }
                texts.addView(
                    TextView(this@MainActivity).startAligned().apply {
                        text = L10n.isolate(entry.label)
                        textSize = DesignTokens.Type.Body
                        setTextColor(palette.onSurface)
                        fitText(DesignTokens.Type.Body)
                    },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
                texts.addView(
                    TextView(this@MainActivity).startAlignedLtr().apply {
                        text = entry.packageName
                        textSize = DesignTokens.Type.Small
                        setTextColor(palette.onSurfaceVariant)
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                        fitText(DesignTokens.Type.Small)
                    },
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
                row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                val check = TextView(this@MainActivity).startAligned().apply {
                    textSize = DesignTokens.Type.Body
                    typeface = rajdhaniBold
                    setTextColor(palette.primary)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                fun markCheck() {
                    val selected = entry.packageName in stagedPerAppSet
                    check.text = if (selected) "✓" else ""
                    row.contentDescription =
                        L10n.isolate(entry.label) +
                        L10n.t(if (selected) ", selected" else ", not selected")
                }
                markCheck()
                row.addView(check)
                row.setHapticClickListener {
                    if (entry.packageName in stagedPerAppSet) {
                        stagedPerAppSet.remove(entry.packageName)
                    } else {
                        stagedPerAppSet.add(entry.packageName)
                    }
                    markCheck()
                    updateAppsState()
                }
                return row
            }
            var renderedQuery: String? = null
            var renderedSorted: List<AppEntry>? = null
            var renderedRows = 0
            var showMoreView: View? = null
            fun renderRows() {
                val matching = matchingApps()
                // Incremental: Show more appends the next page
                // only. Rebuilding every shown row per page was
                // quadratic in the shown count.
                if (renderedQuery != appSearchQuery ||
                    renderedSorted !== sortedApps
                ) {
                    rowsBox.removeAllViews()
                    renderedQuery = appSearchQuery
                    renderedSorted = sortedApps
                    renderedRows = 0
                    showMoreView = null
                    if (matching.isEmpty()) {
                        rowsBox.addView(TextView(this@MainActivity).startAligned().apply {
                            text = L10n.t(if (sortedApps.isEmpty()) "Loading apps" else "No apps match")
                            textSize = DesignTokens.Type.Detail
                            setTextColor(palette.onSurfaceVariant)
                            setPadding(0, dp(DesignTokens.Space.S2), 0, 0)
                        })
                        return
                    }
                }
                showMoreView?.let { rowsBox.removeView(it) }
                showMoreView = null
                val end = minOf(shownCount, matching.size)
                for (i in renderedRows until end) {
                    rowsBox.addView(appRow(matching[i]))
                }
                renderedRows = end
                if (end < matching.size) {
                    val more = TextView(this@MainActivity).centerAligned().apply {
                        text = L10n.t("Show more apps (${matching.size - end} more)")
                        textSize = DesignTokens.Type.Body
                        typeface = rajdhaniBold
                        minHeight = dp(DesignTokens.Component.MinTouchDp)
                        setTextColor(palette.primary)
                        contentDescription = L10n.t("Show more apps")
                        setHapticClickListener {
                            shownCount += pageSize
                            renderRows()
                        }
                    }
                    showMoreView = more
                    rowsBox.addView(more)
                }
            }
            fun populate(entries: List<AppEntry>) {
                val collator = java.text.Collator.getInstance(
                    L10n.localeFor(L10n.language),
                )
                sortedApps = entries.sortedWith { a, b ->
                    val selA = if (a.packageName in stagedPerAppSet) 0 else 1
                    val selB = if (b.packageName in stagedPerAppSet) 0 else 1
                    if (selA != selB) {
                        selA - selB
                    } else {
                        val sysA = if (a.system) 1 else 0
                        val sysB = if (b.system) 1 else 0
                        if (sysA != sysB) sysA - sysB else collator.compare(a.label, b.label)
                    }
                }
                shownCount = pageSize
                renderRows()
            }
            val search = EditText(this@MainActivity).startAligned(Gravity.CENTER_VERTICAL).apply {
                hint = L10n.t("Search apps")
                contentDescription = L10n.t("Search apps")
                textSize = DesignTokens.Type.Detail
                typeface = bodyFont
                setSingleLine(true)
                setTextColor(palette.onSurface)
                setHintTextColor(palette.onSurfaceVariant)
                background = rounded(palette.surfaceContainer, DesignTokens.Radius.Chip, palette.outlineVariant)
                setPadding(dp(DesignTokens.Space.S2), dp(10), dp(DesignTokens.Space.S2), dp(10))
                minHeight = dp(DesignTokens.Component.MinTouchDp)
                if (appSearchQuery.isNotEmpty()) {
                    setText(appSearchQuery)
                    setSelection(appSearchQuery.length)
                }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        appSearchQuery = s?.toString().orEmpty()
                        shownCount = pageSize
                        renderRows()
                    }
                })
            }
            root.addView(
                search,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(0, dp(DesignTokens.Space.S1), 0, dp(DesignTokens.Space.S1))
                },
            )
            root.addView(rowsBox)
            val cached = cachedApps
            if (cached != null) {
                populate(cached)
            } else if (!appsLoading) {
                appsLoading = true
                renderRows()
                Thread({
                    val pm = packageManager
                    val own = packageName
                    val loaded = ArrayList<AppEntry>()
                    for (info in pm.getInstalledApplications(0)) {
                        if (info.packageName == own) continue
                        loaded.add(
                            AppEntry(
                                packageName = info.packageName,
                                label = localizedAppLabel(info),
                                icon = runCatching { pm.getApplicationIcon(info) }.getOrNull(),
                                system = info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                            ),
                        )
                    }
                    cachedApps = loaded
                    runOnUiThread {
                        appsLoading = false
                        if (!alive() || session.isDismissed) return@runOnUiThread
                        populate(loaded)
                    }
                }, "wayout-app-list").apply { isDaemon = true }.start()
            } else {
                renderRows()
            }
            appListViewCache = root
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
            // The manual bypass list never saves with a line
            // silently dropped: an invalid line blocks the
            // tick and the validation line under the field
            // names it.
            if (ManualRouting.parse(stagedManualBypass).invalid.isNotEmpty()) {
                Toast.makeText(
                    this@MainActivity,
                    L10n.t("Fix the invalid manual bypass lines first."),
                    Toast.LENGTH_LONG,
                ).show()
                return@panelIconButton
            }
            // LAN validation binds only while sharing is on: a stale
            // or half-typed port must not block saving unrelated
            // settings with sharing off. Off keeps the saved port.
            val parsedPort = stagedLanPort.trim().toIntOrNull()
            if (stagedLanSharing && (parsedPort == null || parsedPort !in 1..65535 ||
                    parsedPort == CoreManager.SOCKS_PORT ||
                    parsedPort == AetherSupervisor.PORT)
            ) {
                Toast.makeText(
                    this@MainActivity,
                    L10n.t("Port must be 1 to 65535, not ${CoreManager.SOCKS_PORT} or ${AetherSupervisor.PORT}"),
                    Toast.LENGTH_LONG,
                ).show()
                return@panelIconButton
            }
            // Blank credentials keep the founded default: sharing
            // stays open with no password, never refused.
            val lanPortValue = if (stagedLanSharing) {
                parsedPort!!
            } else {
                parsedPort?.takeIf {
                    it in 1..65535 && it != CoreManager.SOCKS_PORT &&
                        it != AetherSupervisor.PORT
                } ?: Engine.lanPort(this@MainActivity)
            }
            // Only a real LAN edit writes the LAN keys. Writing
            // them on any save materialized the old implicit on
            // into a stored true for users who never chose
            // sharing, and a stored value must keep meaning the
            // user chose it now that absent resolves off
            // (LanSharingPolicy). An unrelated save leaves the
            // sharing key exactly as it stood, absent included.
            val lanSettingsChanged = LanSharingPolicy.settingsChanged(
                stagedSharing = stagedLanSharing,
                stagedAuth = stagedLanAuth,
                stagedUsername = stagedLanUsername.trim(),
                stagedPassword = stagedLanPassword,
                stagedPort = lanPortValue,
                savedSharing = Engine.lanSharing(this@MainActivity),
                savedAuth = Engine.lanAuthEnabled(this@MainActivity),
                savedUsername = Engine.lanUsername(this@MainActivity),
                savedPassword = Engine.lanPassword(this@MainActivity),
                savedPort = Engine.lanPort(this@MainActivity),
            )
            val vpnModeChanged =
                stagedVpnMode != Engine.isVpnMode(this@MainActivity)
            val perAppChanged =
                stagedPerAppEnabled != Engine.perAppEnabled(this@MainActivity)
            val networkSettingsChanged =
                stagedRoutingEnabled != Engine.routingEnabled(this@MainActivity) ||
                    stagedBypassLan != Engine.bypassLan(this@MainActivity) ||
                    stagedGeoSource != Engine.geoSource(this@MainActivity) ||
                    stagedManualBypass != Engine.manualBypass(this@MainActivity) ||
                    stagedPerAppEnabled != Engine.perAppEnabled(this@MainActivity) ||
                    stagedPerAppBypass != Engine.perAppBypass(this@MainActivity) ||
                    stagedPerAppSet.toSet() != Engine.perAppSet(this@MainActivity) ||
                    stagedVpnMode != Engine.isVpnMode(this@MainActivity) ||
                    stagedKillSwitch != Engine.killSwitch(this@MainActivity) ||
                    lanSettingsChanged
            Engine.setRoutingEnabled(this@MainActivity, stagedRoutingEnabled)
            Engine.setBypassLan(this@MainActivity, stagedBypassLan)
            Engine.setVpnMode(this@MainActivity, stagedVpnMode)
            Engine.setKillSwitch(this@MainActivity, stagedKillSwitch)
            if (lanSettingsChanged) {
                Engine.setLanProxy(
                    this@MainActivity, stagedLanSharing, stagedLanAuth,
                    stagedLanUsername.trim(), stagedLanPassword, lanPortValue,
                )
            }
            Engine.setGeoSource(this@MainActivity, stagedGeoSource)
            Engine.setManualBypass(this@MainActivity, stagedManualBypass)
            Engine.setPerAppEnabled(this@MainActivity, stagedPerAppEnabled)
            Engine.setPerAppBypass(this@MainActivity, stagedPerAppBypass)
            Engine.setPerAppSet(this@MainActivity, stagedPerAppSet.toSet())
            val themeChanged = stagedTheme.id != Engine.appThemeId(this@MainActivity) ||
                stagedPureBlack != Engine.pureBlack(this@MainActivity) ||
                stagedAccent.id != Engine.appAccentId(this@MainActivity)
            Engine.setAppThemeId(this@MainActivity, stagedTheme.id)
            Engine.setPureBlack(this@MainActivity, stagedPureBlack)
            Engine.setAppAccentId(this@MainActivity, stagedAccent.id)
            val languageChanged = stagedLanguage != L10n.language
            if (languageChanged) L10n.save(this@MainActivity, stagedLanguage)
            // Honest apply narration (slice 3): routing, bypass
            // LAN, per-app and geo source land on the next
            // connection, and the status line says so while a
            // session is running instead of implying live apply.
            if (networkSettingsChanged) Engine.narrateSettingsSaved()
            // GPS is not a network setting: the tick applies
            // or restores it live against a standing session
            // through the service command, and narrates its
            // own outcome. With no session it reconciles at
            // once here, so turning it off never waits.
            val gpsSettingsChanged =
                stagedGpsEnabled != Engine.gpsEnabled(this@MainActivity)
            // The mode seam: GPS stands down in proxy or split
            // mode, so a mode or split change with GPS on must
            // reconcile too, even when the GPS switch itself
            // never moved. Without this the spoof kept
            // standing in the mode that forbids it, or stayed
            // down after returning to full VPN.
            val gpsReconcileNeeded = gpsSettingsChanged ||
                ((vpnModeChanged || perAppChanged) && stagedGpsEnabled)
            if (gpsReconcileNeeded) {
                if (gpsSettingsChanged) {
                    Engine.setGpsSpoofing(
                        this@MainActivity, stagedGpsEnabled,
                        GpsSpoofPolicy.Source.FOLLOW_EXIT, "", "",
                    )
                }
                val sessionStanding = Engine.phase != Engine.Phase.OFF &&
                    Engine.phase != Engine.Phase.FAILED
                if (sessionStanding) {
                    runCatching {
                        startForegroundService(
                            Intent(
                                this@MainActivity,
                                WayOutVpnService::class.java,
                            ).setAction(WayOutVpnService.ACTION_GPS_RECONCILE),
                        )
                    }.onFailure {
                        reconcileGpsNoSessionAsync()
                    }
                } else {
                    reconcileGpsNoSessionAsync()
                }
                if (gpsSettingsChanged) {
                    Engine.noteStep(
                        if (stagedGpsEnabled) {
                            "GPS spoofing saved, applies while connected"
                        } else {
                            "GPS spoofing turned off, real location restored"
                        },
                    )
                }
            }
            preservedSettings = null
            unregisterOverlay(OverlayKind.SETTINGS)
            if (themeChanged || languageChanged) {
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
        val sectionTitles = ArrayList<String>()
        val sectionHeaders = ArrayList<LinearLayout>()
        // Expand and collapse animate the body's real height on the
        // M3 emphasized curve, content fading with it. A fade pop
        // with a layout jump is what made sections feel raw.
        val sectionOpen = HashMap<LinearLayout, Boolean>()
        fun animateSectionHeight(body: LinearLayout, open: Boolean) {
            sectionOpen[body] = open
            // The one shared submenu road, same tokens and
            // curves as the country submenus.
            animateSubmenuBody(body, open)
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
                // 48dp box, glyph kept small by padding: the touch
                // floor without a bigger visual circle's glyph.
                setPadding(dp(14), dp(14), dp(14), dp(14))
                background = rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Full)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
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
                contentDescription = L10n.t(title)
                setHapticClickListener {
                    // Open state, not visibility: a collapsing
                    // section is still visible, and reading
                    // visibility made a re-tap collapse it again.
                    val opening = sectionOpen[body] != true
                    contentDescription =
                        L10n.t(title) + L10n.t(if (opening) ", expanded" else ", collapsed")
                    for ((index, other) in sectionBodies.withIndex()) {
                        if (other !== body && sectionOpen[other] == true) {
                            animateSectionHeight(other, open = false)
                            sectionChevrons[index].animate().rotation(0f)
                                .setDuration(DesignTokens.Motion.CollapseMs)
                                .setInterpolator(DesignTokens.Motion.emphasizedAccelerate()).start()
                        }
                    }
                    animateSectionHeight(body, open = opening)
                    chevron.animate().rotation(if (opening) 180f else 0f)
                        .setDuration(
                            // Proportional to the turn left,
                            // in sync with the body reveal.
                            ((if (opening) {
                                DesignTokens.Motion.ExpandMs
                            } else {
                                DesignTokens.Motion.CollapseMs
                            }) * kotlin.math.abs(
                                (if (opening) 180f else 0f) -
                                    chevron.rotation,
                            ) / 180f).toLong().coerceAtLeast(80L),
                        )
                        .setInterpolator(
                            if (opening) DesignTokens.Motion.emphasized()
                            else DesignTokens.Motion.emphasizedAccelerate(),
                        ).start()
                }
            }
            addPressScale(header)
            header.addView(
                TextView(this).startAligned().apply {
                    text = L10n.t(title)
                    textSize = DesignTokens.Type.Body
                    typeface = rajdhaniBold
                    setTextColor(palette.onSurface)
                    importantForAccessibility =
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            header.addView(chevron, LinearLayout.LayoutParams(dp(DesignTokens.Component.MinTouchDp), dp(DesignTokens.Component.MinTouchDp)))
            body.addView(TextView(this).startAligned().apply {
                text = L10n.t(explanation)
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
            sectionTitles.add(title)
            sectionHeaders.add(header)
            return body
        }
        // Battery reliability above everything (user order
        // 2026-12-14): while Android still optimizes WayOut, a
        // reddish entry tells the user to disable battery
        // optimization and sends them to that screen; the
        // moment the exemption stands it hides itself (the
        // onResume recheck), so a fixed phone never sees it.
        // Not a staged setting: it is a system state, applied
        // in system settings, the tick neither saves nor
        // discards it.
        val batteryCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1), dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1))
            background = rounded(
                palette.errorContainer, DesignTokens.Radius.Card, palette.error,
            )
            visibility =
                if (BatteryReliability.isUnrestricted(this@MainActivity)) View.GONE
                else View.VISIBLE
            contentDescription = L10n.t("Disable battery optimization")
            setHapticClickListener {
                BatteryReliability.openBatterySettings(this@MainActivity)
            }
        }
        addPressScale(batteryCard)
        batteryCard.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_step_warn)
                setColorFilter(palette.error)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                marginEnd = dp(DesignTokens.Space.S1)
            },
        )
        val batteryTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        batteryTexts.addView(TextView(this).startAligned().apply {
            text = L10n.t("Disable battery optimization")
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            setTextColor(palette.error)
        })
        batteryTexts.addView(TextView(this).startAligned().apply {
            text = L10n.t(
                "Android can pause WayOut with the screen off, and the " +
                    "local network proxy stops. Set battery use to " +
                    "unrestricted (no restrictions).",
            )
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.25f)
        })
        batteryCard.addView(
            batteryTexts,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        batteryCard.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_open_new)
                setColorFilter(palette.error)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                marginStart = dp(DesignTokens.Space.S1)
            },
        )
        content.addView(batteryCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(DesignTokens.Space.S1) })
        batteryEntry = batteryCard
        // Language at the very top: Persian with the lion and
        // sun flag, English, Simplified Chinese and Russian,
        // each named in its own language. Staged like every
        // other setting; the tick saves and the activity
        // recreates in the new language, direction and font
        // included.
        val languageBody = section(
            "Language",
            "Language of the app. Applies when you save.",
        )
        val languageMarks = ArrayList<TextView>()
        val languageRows = ArrayList<LinearLayout>()
        val languageChoices = listOf(
            L10n.PERSIAN to "پارسی",
            L10n.ENGLISH to "English",
            L10n.CHINESE to "简体中文",
            L10n.RUSSIAN to "Русский",
        )
        fun markLanguages() {
            val langs = languageChoices.map { it.first }
            for ((index, lang) in langs.withIndex()) {
                val mark = languageMarks[index]
                if (lang == stagedLanguage) {
                    mark.text = "●"
                    mark.setTextColor(palette.primary)
                } else {
                    mark.text = "○"
                    mark.setTextColor(palette.onSurfaceVariant)
                }
                if (index < languageRows.size) {
                    languageRows[index].contentDescription =
                        languageChoices[index].second +
                            if (lang == stagedLanguage) L10n.t(", selected") else ""
                }
            }
        }
        for ((lang, label) in languageChoices) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
                val states = StateListDrawable()
                states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                background = states
                contentDescription = label
                setHapticClickListener {
                    stagedLanguage = lang
                    markLanguages()
                }
            }
            addPressScale(row)
            if (lang == L10n.PERSIAN) {
                row.addView(
                    ImageView(this).apply {
                        setImageResource(R.drawable.ic_flag_lion_sun)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(dp(30), dp(20)).apply {
                        marginEnd = dp(DesignTokens.Space.S1)
                    },
                )
            } else {
                row.addView(
                    TextView(this).centerAligned().apply {
                        text = when (lang) {
                            L10n.CHINESE -> "🇨🇳"
                            L10n.RUSSIAN -> "🇷🇺"
                            else -> "🇬🇧"
                        }
                        textSize = DesignTokens.Type.Body
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(dp(30), dp(20)).apply {
                        marginEnd = dp(DesignTokens.Space.S1)
                    },
                )
            }
            row.addView(
                selectorLabel(label),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            val mark = TextView(this).centerAligned().apply {
                textSize = DesignTokens.Type.Detail
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            languageMarks.add(mark)
            languageRows.add(row)
            row.addView(mark, LinearLayout.LayoutParams(dp(24), LinearLayout.LayoutParams.WRAP_CONTENT))
            languageBody.addView(row)
        }
        markLanguages()
        val appearanceBody = section(
            "Appearance",
            "Dark is the deep navy Obsidian. Light is the pearl Daylight. Pure black turns dark into true black, cards outlined in hairline. Under them, pick a color theme: the current look stays the default, seven accents and Material You recolor every element.",
        )
        val systemDarkNow = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val themeMarks = ArrayList<TextView>()
        val themeRows = ArrayList<LinearLayout>()
        val themeDots = ArrayList<View>()
        fun markThemes() {
            // The selected circle previews the staged accent's
            // primary, the set theme's color, not the saved one.
            val stagedPrimary = DesignTokens.accentSwatch(
                stagedAccent,
                DesignTokens.themeIsDark(stagedTheme, systemDarkNow),
                stagedPureBlack, this@MainActivity,
            ).first
            for ((index, mode) in DesignTokens.ThemeMode.entries.withIndex()) {
                val mark = themeMarks[index]
                if (mode == stagedTheme) {
                    mark.text = "\u25cf"
                    mark.setTextColor(
                        DesignTokens.previewOn(
                            stagedPrimary, palette.surfaceContainer,
                            palette.onSurface,
                        ),
                    )
                } else {
                    mark.text = "\u25cb"
                    mark.setTextColor(palette.onSurfaceVariant)
                }
                if (index < themeRows.size) {
                    themeRows[index].contentDescription = L10n.t(mode.displayName) +
                        L10n.t(" theme") + if (mode == stagedTheme) L10n.t(", selected") else ""
                }
            }
        }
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
                contentDescription = L10n.t(mode.displayName) + L10n.t(" theme")
                setHapticClickListener {
                    stagedTheme = mode
                    markThemes()
                    refreshAccentSwatchesHook()
                }
            }
            addPressScale(row)
            val swatch = DesignTokens.themeSwatch(
                mode, stagedPureBlack, systemDarkNow, stagedAccent, this@MainActivity,
            )
            for (dotColor in listOf(swatch.first, swatch.second, swatch.third)) {
                val dot = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(dotColor)
                        setStroke(dp(1), palette.outlineVariant)
                    }
                }
                themeDots.add(dot)
                row.addView(dot, LinearLayout.LayoutParams(dp(14), dp(14)).apply {
                    marginEnd = dp(DesignTokens.Space.S1 / 2)
                })
            }
            row.addView(
                selectorLabel(L10n.t(mode.displayName)).apply {
                    setPaddingRelative(dp(DesignTokens.Space.S1), 0, 0, 0)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            val mark = TextView(this).startAligned().apply { textSize = DesignTokens.Type.Detail; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            themeMarks.add(mark)
            themeRows.add(row)
            row.addView(mark)
            appearanceBody.addView(row)
        }
        markThemes()
        val pureBlackSwitch = paletteSwitch(stagedPureBlack) { isChecked ->
            stagedPureBlack = isChecked
            refreshAccentSwatchesHook()
        }
        appearanceBody.addView(switchRow("Pure black", pureBlackSwitch))
        // Color themes under Light, Dark, System and Pure black
        // (user order 2026-12-14): the current look is the default,
        // seven accents plus Material You. Each row carries its
        // primary into secondary into tertiary gradient as one
        // swatch, so the row itself proves the theme is not
        // unicolor. Staged like every setting; the tick saves and
        // recreates.
        appearanceBody.addView(TextView(this).startAligned().apply {
            text = L10n.t("Color theme")
            textSize = DesignTokens.Type.Detail
            typeface = rajdhaniBold
            letterSpacing = if (L10n.language == L10n.ENGLISH) 0.08f else 0f
            setTextColor(palette.onSurfaceVariant)
            setPadding(dp(DesignTokens.Space.S1), dp(16), dp(DesignTokens.Space.S1), dp(4))
        })
        val accentMarks = ArrayList<TextView>()
        val accentRows = ArrayList<LinearLayout>()
        val accentSwatches = ArrayList<View>()
        val accentMarkColors = ArrayList<Int>()
        fun accentDarkNow(): Boolean =
            DesignTokens.themeIsDark(stagedTheme, systemDarkNow)
        fun markAccents() {
            for ((index, accent) in DesignTokens.Accent.entries.withIndex()) {
                val mark = accentMarks[index]
                val ownColor = accentMarkColors.getOrElse(index) { palette.primary }
                // A preview primary from the other mode
                // can wash out on the standing row; the
                // mark falls back to ink it can be seen in.
                val markColor = DesignTokens.previewOn(
                    ownColor, palette.surfaceContainer,
                    palette.onSurfaceVariant,
                )
                if (accent == stagedAccent) {
                    mark.text = "\u25cf"
                    mark.setTextColor(markColor)
                } else {
                    mark.text = "\u25cb"
                    mark.setTextColor(markColor)
                }
                if (index < accentRows.size) {
                    accentRows[index].contentDescription =
                        L10n.t(accent.displayName) + L10n.t(" color theme") +
                            if (accent == stagedAccent) L10n.t(", selected") else ""
                }
            }
        }
        fun refreshAccentSwatches() {
            for ((index, accent) in DesignTokens.Accent.entries.withIndex()) {
                if (index >= accentSwatches.size) break
                val triple = DesignTokens.accentSwatch(
                    accent, accentDarkNow(), stagedPureBlack, this@MainActivity,
                )
                accentSwatches[index].background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(triple.first, triple.second, triple.third),
                ).apply {
                    shape = GradientDrawable.OVAL
                    setStroke(dp(1), palette.outlineVariant)
                }
                // The selection circle takes its own row theme
                // primary too, every row, not the current palette.
                if (index < accentMarkColors.size) accentMarkColors[index] = triple.first
                else accentMarkColors.add(triple.first)
            }
            // Mode row circles preview the staged accent too:
            // canvas, card and primary per mode, refreshed on
            // every accent, mode and pure black change.
            if (themeDots.size == DesignTokens.ThemeMode.entries.size * 3) {
                for ((index, mode) in DesignTokens.ThemeMode.entries.withIndex()) {
                    val swatch = DesignTokens.themeSwatch(
                        mode, stagedPureBlack, systemDarkNow, stagedAccent, this@MainActivity,
                    )
                    for ((offset, dotColor) in listOf(swatch.first, swatch.second, swatch.third).withIndex()) {
                        themeDots[index * 3 + offset].background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(dotColor)
                            setStroke(dp(1), palette.outlineVariant)
                        }
                    }
                }
                markThemes()
            }
            if (accentMarks.size == DesignTokens.Accent.entries.size) markAccents()
        }
        for (accent in DesignTokens.Accent.entries) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
                val states = StateListDrawable()
                states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                background = states
                contentDescription = L10n.t(accent.displayName) + L10n.t(" color theme")
                setHapticClickListener {
                    stagedAccent = accent
                    markAccents()
                    refreshAccentSwatchesHook()
                }
            }
            addPressScale(row)
            val swatchView = View(this)
            accentSwatches.add(swatchView)
            row.addView(swatchView, LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                marginEnd = dp(DesignTokens.Space.S1)
            })
            row.addView(
                selectorLabel(L10n.t(accent.displayName)),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            val mark = TextView(this).startAligned().apply { textSize = DesignTokens.Type.Detail; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            accentMarks.add(mark)
            accentRows.add(row)
            row.addView(mark)
            appearanceBody.addView(row)
        }
        refreshAccentSwatchesHook = { refreshAccentSwatches() }
        refreshAccentSwatches()
        markAccents()
        val modeBody = section(
            "Connection mode",
            "VPN covers the whole phone. Proxy only serves the SOCKS proxy, no VPN. " +
                "Both can share the SOCKS proxy on your local network while " +
                "connected, set below. Applies on the next connection.",
        )
        val modeMarks = ArrayList<TextView>()
        val modeRows = ArrayList<LinearLayout>()
        fun markModes() {
            modeMarks[0].text = if (stagedVpnMode) "\u25cf" else "\u25cb"
            modeMarks[1].text = if (stagedVpnMode) "\u25cb" else "\u25cf"
            if (modeRows.size == 2) {
                modeRows[0].contentDescription =
                    "VPN" + if (stagedVpnMode) L10n.t(", selected") else ""
                modeRows[1].contentDescription =
                    L10n.t("Proxy only") + if (stagedVpnMode) "" else L10n.t(", selected")
            }
        }
        for ((label, vpn) in listOf("VPN" to true, "Proxy only" to false)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
                contentDescription = label
                setHapticClickListener { stagedVpnMode = vpn; markModes() }
            }
            addPressScale(row)
            row.addView(
                selectorLabel(L10n.t(label)),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            val mark = TextView(this).startAligned().apply { textSize = DesignTokens.Type.Detail; setTextColor(palette.primary); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            modeMarks.add(mark)
            modeRows.add(row)
            row.addView(mark)
            modeBody.addView(row)
        }
        markModes()
        // Kill switch inside Connection (user order
        // 2026-12-15, Windscribe adapted): staged like the
        // mode, tick saves, applies next connection. Greyed
        // in Proxy only, which has no TUN to hold.
        val killSwitchSwitch = paletteSwitch(stagedKillSwitch) { isChecked ->
            stagedKillSwitch = isChecked
        }
        val killSwitchRow = switchRow("Kill switch", killSwitchSwitch)
        modeBody.addView(killSwitchRow)
        val killSwitchNote = TextView(this).startAligned().apply {
            text = L10n.t(
                "Blocks other apps' traffic while WayOut searches or has " +
                    "failed, until you retry or disconnect. Apps split " +
                    "tunneling leaves out stay direct. Bypass LAN is off " +
                    "while this is on. Captive portal sign-in is blocked " +
                    "too. VPN mode only.",
            )
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.25f)
        }
        modeBody.addView(killSwitchNote)
        // Always-on guidance: Android owns the switch, so this
        // row opens Android VPN settings at once, not staged,
        // and claims no On or Off state it cannot read here.
        val alwaysOnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
            setPadding(0, dp(12), 0, dp(12))
            contentDescription = L10n.t("Always-on VPN")
            setHapticClickListener {
                val opened = runCatching {
                    startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
                }.isSuccess
                if (!opened) {
                    runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                }
            }
        }
        addPressScale(alwaysOnRow)
        val alwaysOnTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        alwaysOnTexts.addView(TextView(this).startAligned().apply {
            text = L10n.t("Always-on VPN")
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
        })
        alwaysOnTexts.addView(TextView(this).startAligned().apply {
            text = L10n.t(
                "Android keeps WayOut connected and restarts it after " +
                    "reboot. Turn on Always-on VPN and Block connections " +
                    "without VPN for WayOut in Android VPN settings.",
            )
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.25f)
        })
        alwaysOnRow.addView(
            alwaysOnTexts,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        alwaysOnRow.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_open_new)
                setColorFilter(palette.onSurfaceVariant)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                marginStart = dp(DesignTokens.Space.S1)
            },
        )
        modeBody.addView(alwaysOnRow)
        fun refreshKillSwitchRow() {
            killSwitchSwitch.isEnabled = stagedVpnMode
            killSwitchRow.alpha = if (stagedVpnMode) 1f else 0.45f
            killSwitchNote.alpha = if (stagedVpnMode) 1f else 0.45f
        }
        // Mode clicks refresh the kill switch row beside the
        // radio marks.
        for ((index, row) in modeRows.withIndex()) {
            row.setHapticClickListener {
                stagedVpnMode = index == 0
                markModes()
                refreshKillSwitchRow()
            }
        }
        refreshKillSwitchRow()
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
            EditText(this).startAligned(Gravity.CENTER_VERTICAL).apply {
                this.hint = L10n.t(hint)
                contentDescription = L10n.t(hint)
                minHeight = dp(DesignTokens.Component.MinTouchDp)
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
                typeface = bodyFont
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
        lanBody.addView(TextView(this).startAligned().apply {
            text = L10n.t("Port")
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
            setPadding(0, dp(DesignTokens.Space.S1), 0, dp(4))
        })
        lanBody.addView(lanPortField, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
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
        // GPS spoofing entry directly after Routing
        // (user order): opening it shows the explanation, one
        // switch, and the Developer options button for the
        // mock location app selection. Body filled below.
        val locationBody = section(
            "GPS spoofing",
            "A VPN changes where your connection appears to come from. " +
                "GPS spoofing can also move this phone's GPS location " +
                "to your exit country while you are connected. " +
                "Android needs WayOut picked as the mock location " +
                "app in Developer options.",
        )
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
        // with a Rajdhani label, but an action,
        // not a staged option. Tapping dismisses the panel and
        // shares at once.
        var armedShareSnapshot: String? = restoredSettings?.armedShareSnapshot
        val shareCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1), dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1))
            background = rounded(
                palette.surfaceContainer, DesignTokens.Radius.Card, palette.outlineVariant,
            )
            contentDescription = L10n.t("Share log. Addresses and destinations redacted.")
            setHapticClickListener {
                // One structured snapshot road for staged and
                // saved alike, every staged field in it:
                // language and accent stood outside the old
                // list, so changing only those discarded
                // them on Share log with no warning. The
                // per-app set sorts, so set order alone never
                // reads as a change, and the password rides
                // as hash plus length, never retained plain
                // in the armed snapshot.
                fun snapshotOf(
                    language: String, routing: Boolean,
                    bypassLan: Boolean, vpnMode: Boolean,
                    killSwitch: Boolean, lanSharing: Boolean,
                    lanAuth: Boolean, lanUsername: String,
                    lanPassword: String, lanPort: String,
                    themeId: String, pureBlack: Boolean,
                    accentId: String, geoSource: String,
                    manualBypass: String, perAppEnabled: Boolean,
                    perAppBypass: Boolean, perAppSet: Set<String>,
                    gpsEnabled: Boolean,
                ): String = listOf<Any?>(
                    language, routing, bypassLan, vpnMode,
                    killSwitch, lanSharing, lanAuth,
                    lanUsername.hashCode(), lanUsername.length,
                    lanPassword.hashCode(), lanPassword.length,
                    lanPort, themeId, pureBlack, accentId,
                    geoSource, manualBypass, perAppEnabled,
                    perAppBypass, perAppSet.sorted(), gpsEnabled,
                ).toString()
                val stagedSnapshot = snapshotOf(
                    stagedLanguage, stagedRoutingEnabled,
                    stagedBypassLan, stagedVpnMode,
                    stagedKillSwitch, stagedLanSharing,
                    stagedLanAuth, stagedLanUsername,
                    stagedLanPassword, stagedLanPort,
                    stagedTheme.id, stagedPureBlack,
                    stagedAccent.id, stagedGeoSource,
                    stagedManualBypass, stagedPerAppEnabled,
                    stagedPerAppBypass, stagedPerAppSet.toSet(),
                    stagedGpsEnabled,
                )
                val savedSnapshot = snapshotOf(
                    L10n.language,
                    Engine.routingEnabled(this@MainActivity),
                    Engine.bypassLan(this@MainActivity),
                    Engine.isVpnMode(this@MainActivity),
                    Engine.killSwitch(this@MainActivity),
                    Engine.lanSharing(this@MainActivity),
                    Engine.lanAuthEnabled(this@MainActivity),
                    Engine.lanUsername(this@MainActivity),
                    Engine.lanPassword(this@MainActivity),
                    Engine.lanPort(this@MainActivity).toString(),
                    Engine.appThemeId(this@MainActivity),
                    Engine.pureBlack(this@MainActivity),
                    Engine.appAccentId(this@MainActivity),
                    Engine.geoSource(this@MainActivity),
                    Engine.manualBypass(this@MainActivity),
                    Engine.perAppEnabled(this@MainActivity),
                    Engine.perAppBypass(this@MainActivity),
                    Engine.perAppSet(this@MainActivity),
                    Engine.gpsEnabled(this@MainActivity),
                )
                if (stagedSnapshot != savedSnapshot &&
                    armedShareSnapshot != stagedSnapshot
                ) {
                    armedShareSnapshot = stagedSnapshot
                    Toast.makeText(
                        this@MainActivity,
                        L10n.t("Unsaved settings will be discarded. Tap Share log again to continue."),
                        Toast.LENGTH_LONG,
                    ).show()
                    return@setHapticClickListener
                }
                session.dismiss()
                shareLog()
            }
        }
        val shareTexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        shareTexts.addView(TextView(this).startAligned().apply {
            text = L10n.t("Share log")
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        shareTexts.addView(TextView(this).startAligned().apply {
            // The export redacts IP addresses, destinations,
            // candidate endpoints, the Wi-Fi or carrier name and
            // the device model. The warning names what still
            // rides along before the chooser opens.
            text = L10n.t("IPs, destinations and network name are redacted. " +
                "It still holds config names, countries, timing and error text.")
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        })
        // Leading sign, like every other settings row: in
        // Persian it stands at the right where the text
        // begins. Trailing, it sat stranded at the left with
        // the body text running into it (user report
        // 2026-12-13, screenshot).
        val shareIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_share)
            setColorFilter(palette.onSurfaceVariant)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        shareCard.addView(shareIcon, LinearLayout.LayoutParams(dp(32), dp(32)))
        shareCard.addView(
            shareTexts,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(DesignTokens.Space.S1) },
        )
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
            TextView(this).startAligned().apply {
                text = L10n.t("Routing")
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
                playMainHaptic()
                stagedRoutingEnabled = isChecked
            }
        }
        routingSwitch.contentDescription = L10n.t("Routing")
        routingRow.contentDescription = L10n.t("Routing")
        routingRow.addView(routingSwitch)
        routingRow.setOnClickListener { routingSwitch.isChecked = !routingSwitch.isChecked }
        routingBody.addView(routingRow)

        // Bypass LAN belongs to routing (user order 2026-12-13):
        // it decides whether local traffic enters the tunnel at
        // all, so it lives inside the Routing entry under the
        // routing switch, not as its own settings card. Staging
        // is unchanged: the switch only mutates stagedBypassLan
        // and the header tick saves it with everything else.
        val bypassLanSwitch = paletteSwitch(stagedBypassLan) { isChecked ->
            stagedBypassLan = isChecked
        }
        bypassLanSwitch.contentDescription = L10n.t("Bypass LAN")
        val bypassLanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(0, dp(DesignTokens.Space.S1), 0, dp(DesignTokens.Space.S1))
            contentDescription = L10n.t("Bypass LAN")
            setOnClickListener { bypassLanSwitch.isChecked = !bypassLanSwitch.isChecked }
        }
        val bypassTexts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bypassTexts.addView(TextView(this).startAligned().apply {
            text = L10n.t("Bypass LAN")
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
        })
        bypassTexts.addView(TextView(this).startAligned().apply {
            text = L10n.t("Local network goes direct. Applies on the next connection.")
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        })
        bypassLanRow.addView(
            bypassTexts,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        bypassLanRow.addView(bypassLanSwitch)
        routingBody.addView(bypassLanRow)


        // The routing data source rows, the country rows' shape with a
        // radio mark for the staged source.
        routingBody.addView(TextView(this).startAligned().apply {
            text = L10n.t("ROUTING DATA")
            textSize = DesignTokens.Type.Label
            typeface = rajdhaniBold
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(DesignTokens.Space.S3), 0, dp(DesignTokens.Space.S1))
        })
        routingBody.addView(TextView(this).startAligned().apply {
            text = L10n.t("Iran and Russia send local sites direct. Applies on the next connection.")
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, 0, 0, dp(DesignTokens.Space.S1))
        })
        val indicators = ArrayList<TextView>()
        val sourceRows = ArrayList<LinearLayout>()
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
                if (index < sourceRows.size) {
                    sourceRows[index].contentDescription = L10n.t(source.displayName) +
                        if (source.id == stagedGeoSource) L10n.t(", selected") else ""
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
                contentDescription = L10n.t(source.displayName)
                setHapticClickListener {
                    stagedGeoSource = source.id
                    markSources()
                }
            }
            addPressScale(row)
            row.addView(
                selectorLabel(L10n.t(source.displayName)),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            val mark = TextView(this).startAligned().apply { textSize = DesignTokens.Type.Detail; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            indicators.add(mark)
            sourceRows.add(row)
            row.addView(mark)
            routingBody.addView(row)
        }
        markSources()

        // The update button and its status line.
        val status = TextView(this).startAligned().apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
        }
        status.text = L10n.t(geoStatusLine(failed = false))
        var updating = false
        val updateButton = Button(this).centerAligned().apply {
            text = L10n.t("Update routing data")
            textSize = DesignTokens.Type.Body
            fitText(DesignTokens.Type.Body)
            isAllCaps = false
            setTextColor(palette.onPrimary)
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
            states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
            background = RippleDrawable(ColorStateList.valueOf(rippleOf(palette.onPrimary)), states, rounded(palette.onPrimary, DesignTokens.Radius.Full))
            setHapticClickListener {
                if (updating) return@setHapticClickListener
                if (stagedGeoSource != Engine.geoSource(this@MainActivity)) {
                    status.text = L10n.t("Save settings first, then update routing data.")
                    return@setHapticClickListener
                }
                updating = true
                isEnabled = false
                status.text = L10n.t("Updating...")
                GeoAssets.update(this@MainActivity) { ok ->
                    runOnUiThread {
                        if (!alive() || session.isDismissed) return@runOnUiThread
                        updating = false
                        isEnabled = true
                        status.text = L10n.t(geoStatusLine(failed = !ok))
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

        // Manual bypass at the bottom of the Routing entry
        // (user order), after the routing data
        // source rows, the update button and its status.
        // Staged like every setting: the fields mutate only
        // the staged values and the header tick saves, blocked
        // while any line is invalid so nothing is silently
        // dropped. Labels mirror with the language; the
        // fields themselves are always LTR, domains, IPs and
        // SNI names are Latin text in every language.
        fun manualLabel(title: String): TextView = TextView(this).startAligned().apply {
            text = L10n.t(title)
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
            setPadding(0, dp(DesignTokens.Space.S3), 0, dp(DesignTokens.Space.S1))
        }
        fun manualNote(note: String): TextView = TextView(this).startAligned().apply {
            text = L10n.t(note)
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.25f)
            setPadding(0, 0, 0, dp(DesignTokens.Space.S1))
        }
        // The validation line under a manual field: the valid
        // count, or the invalid line numbers, first twelve
        // named and the rest counted, so a huge broken paste
        // stays one short line instead of a wall. Kept entries
        // the parser warns on (ManualRouting Parsed.warnings:
        // a broad scope, an unproven geo category) ride a
        // second line in the same shape: the entry stands,
        // user ordered, and its reach is named before it does.
        fun validationText(
            validCount: Int,
            invalidLines: List<Int>,
            emptyText: String,
            warningLines: List<Int> = emptyList(),
        ): String {
            val base = when {
                invalidLines.isNotEmpty() -> {
                    val shown = invalidLines.take(12).joinToString(", ")
                    val rest = invalidLines.size - 12
                    L10n.t(
                        if (rest > 0) "Invalid lines: $shown and $rest more"
                        else "Invalid lines: $shown",
                    )
                }
                validCount == 0 -> L10n.t(emptyText)
                validCount == 1 -> L10n.t("1 valid entry")
                else -> L10n.t("$validCount valid entries")
            }
            if (warningLines.isEmpty()) return base
            val shown = warningLines.take(12).joinToString(", ")
            val rest = warningLines.size - 12
            return base + "\n" + L10n.t(
                if (rest > 0) "Warning lines: $shown and $rest more"
                else "Warning lines: $shown",
            )
        }
        fun manualField(
            initial: String,
            hintText: String,
            description: String,
            onChange: (String) -> Unit,
        ): EditText = EditText(this).ltrAligned().apply {
            hint = hintText
            contentDescription = L10n.t(description)
            setText(initial)
            textSize = DesignTokens.Type.Detail
            // Monospace-ish: domains and IPs line up and a
            // stray character stands out.
            typeface = Typeface.MONOSPACE
            setSingleLine(false)
            minLines = 5
            // A huge paste scrolls inside the field instead
            // of stretching the whole settings panel.
            maxLines = 10
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(palette.onSurface)
            setHintTextColor(palette.onSurfaceVariant)
            background = rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip, palette.outlineVariant)
            // The field scrolls its own overflow: without
            // disallowing parent intercept, a drag inside
            // a long paste scrolled the settings panel and
            // the field text past ten lines was unreachable.
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN ||
                    event.actionMasked == MotionEvent.ACTION_MOVE
                ) {
                    view.parent?.requestDisallowInterceptTouchEvent(
                        canScrollVertically(1) || canScrollVertically(-1),
                    )
                }
                false
            }
            setPadding(dp(DesignTokens.Space.S2), dp(10), dp(DesignTokens.Space.S2), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    onChange(s?.toString().orEmpty())
                }
            })
        }
        fun validationLine(): TextView = TextView(this).startAligned().apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
        }
        routingBody.addView(manualLabel("Manual bypass"))
        routingBody.addView(manualNote(
            "One per line: an IP, a CIDR range, a domain or an SNI name. " +
                "Prefixes:",
        ))
        // The prefix syntax is code, not prose: its own
        // left-to-right line in every language, monospace,
        // so colons and order read exactly as typed even
        // inside the Persian paragraph around it (user
        // screenshot 2026-12-25). It wraps left-aligned
        // on a narrow phone instead of shrinking.
        routingBody.addView(TextView(this).ltrAligned().apply {
            text = "domain: full: keyword: regexp: geosite: " +
                "geoip: ip: cidr: sni:"
            textSize = DesignTokens.Type.Detail
            typeface = Typeface.MONOSPACE
            setTextColor(palette.onSurface)
            setLineSpacing(0f, 1.3f)
            background = rounded(
                palette.surfaceContainerHigh, DesignTokens.Radius.Chip,
                palette.outlineVariant,
            )
            setPadding(
                dp(DesignTokens.Space.S2), dp(8),
                dp(DesignTokens.Space.S2), dp(8),
            )
            contentDescription = text
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(DesignTokens.Space.S1) })
        routingBody.addView(manualNote(
            "A pasted URL or host:port is read as its host, and " +
                "*.example.com covers subdomains. For an " +
                "international domain, use its punycode form (xn--...). " +
                "Blank lines, # comments and duplicates are fine.",
        ))
        routingBody.addView(manualNote(
            "These go direct, outside the tunnel, including any private " +
                "or reserved address you add. Applies on the next " +
                "connection or exit switch. Guests on your local network " +
                "never use this list, and apps split tunneling leaves " +
                "out already go direct. The kill switch still blocks " +
                "traffic while WayOut searches or has failed.",
        ))
        val bypassValidation = validationLine()
        fun refreshBypassValidation() {
            val parsed = ManualRouting.parse(stagedManualBypass)
            bypassValidation.text = validationText(
                parsed.domainRules.size + parsed.ipRules.size,
                parsed.invalid.map { it.line },
                "No manual bypass entries",
                parsed.warnings.map { it.line },
            )
            bypassValidation.setTextColor(
                when {
                    parsed.invalid.isNotEmpty() -> palette.error
                    parsed.warnings.isNotEmpty() ->
                        toneOf(Cleanness.gradientColors()[1])
                    else -> palette.onSurfaceVariant
                },
            )
        }
        // Validation is debounced: re-parsing a huge list on
        // every keystroke would hitch typing. The staged
        // value itself updates at once, and the tick parses
        // it directly, so no invalid line can slip through
        // inside the debounce window.
        var bypassValidationRun: Runnable? = null
        val bypassField = manualField(
            stagedManualBypass,
            "example.com\n*.example.com\n" +
                "https://example.com/path\n" +
                "192.168.1.10\ngeoip:ir",
            "Manual bypass",
        ) { text ->
            stagedManualBypass = text
            bypassValidationRun?.let { bypassValidation.removeCallbacks(it) }
            val run = Runnable { refreshBypassValidation() }
            bypassValidationRun = run
            bypassValidation.postDelayed(run, 250)
        }
        routingBody.addView(
            bypassField,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        routingBody.addView(bypassValidation)
        refreshBypassValidation()
        routingBody.addView(manualNote(
            "Your entries stay on this phone and are not written to the shared log.",
        ).apply { setPadding(0, dp(DesignTokens.Space.S1), 0, 0) })

        // Location body, simplified (user order): one GPS
        // spoof switch, the point follows the proven exit
        // country automatically, and only the necessary
        // Developer options redirection, Windscribe-like.
        // No coordinate picker, no country presets, no
        // follow controls. Setup status is one line.
        locationBody.addView(manualNote(
            "While connected, WayOut can report a GPS location in " +
                "your exit country. It works only while connected: " +
                "disconnecting restores your real location. " +
                "WayOut never reads your real GPS position.",
        ))
        val gpsStandingLine = validationLine()
        val gpsSetupLine = validationLine()
        var refreshGpsUi: () -> Unit = {}
        val gpsSwitch = paletteSwitch(stagedGpsEnabled) { isChecked ->
            stagedGpsEnabled = isChecked
            refreshGpsUi()
        }
        locationBody.addView(switchRow("GPS spoofing", gpsSwitch))
        locationBody.addView(gpsStandingLine)
        locationBody.addView(gpsSetupLine)
        val developerOptionsButton = Button(this).centerAligned().apply {
            text = L10n.t("Open mock location app selection")
            textSize = DesignTokens.Type.Body
            fitText(DesignTokens.Type.Body)
            isAllCaps = false
            setTextColor(palette.onPrimary)
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
            states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
            background = RippleDrawable(ColorStateList.valueOf(rippleOf(palette.onPrimary)), states, rounded(palette.primary, DesignTokens.Radius.Full))
            setHapticClickListener {
                // Try Developer options first whatever the
                // flag says (vendor and API 37 unknown):
                // neutral fallback to About phone, where
                // Build number lives, then a plain toast.
                // The highlight extras are the AOSP Settings
                // road (SettingsActivity.EXTRA_FRAGMENT_ARG_KEY
                // plus the fragment arguments bundle): stock
                // Settings scrolls to the named preference and
                // flashes it. They are internal, not a public
                // contract, so a vendor Settings that does not
                // honor them (Xiaomi HyperOS included, until
                // proven on device) simply opens Developer
                // options at the top, exactly as before.
                val highlightKey = ":settings:fragment_args_key"
                val mockLocationKey = "mock_location_app"
                val developerOptions = Intent(
                    Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                ).apply {
                    putExtra(highlightKey, mockLocationKey)
                    putExtra(
                        ":settings:show_fragment_args",
                        Bundle().apply {
                            putString(highlightKey, mockLocationKey)
                        },
                    )
                }
                val opened = runCatching {
                    startActivity(developerOptions)
                }.isSuccess || runCatching {
                    startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
                }.isSuccess
                if (!opened) {
                    Toast.makeText(
                        this@MainActivity,
                        L10n.t("Developer options are not available on this phone."),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
        locationBody.addView(
            developerOptionsButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(DesignTokens.Component.MinTouchDp + 4)).apply {
                setMargins(0, dp(DesignTokens.Space.S1), 0, 0)
            },
        )
        locationBody.addView(manualNote(
            "Limits: every spoofed fix is marked as mock, and some " +
                "apps refuse mock locations. Wi-Fi and mobile scanning " +
                "and fused location can still place this phone. " +
                "Force-stopping WayOut can leave the mock standing " +
                "until the next open restores it; in an emergency, " +
                "turn location off in system settings.",
        ).apply { setPadding(0, dp(DesignTokens.Space.S1), 0, 0) })
        refreshGpsUi = {
            val saved = Engine.gpsDesired(this@MainActivity)
            val mockHeld = GpsSpoof.isMockApp(this@MainActivity)
            gpsStandingLine.text = when {
                GpsSpoof.standing == GpsSpoofPolicy.Standing.APPLIED ->
                    L10n.t("Now: spoofing follows the exit country:") + " " +
                        L10n.isolate(
                            Countries.nameOf(GpsSpoof.appliedCountry),
                        )
                GpsSpoof.standing == GpsSpoofPolicy.Standing.LOCATION_OFF ->
                    L10n.t("Now: location is off in system settings.")
                GpsSpoof.standing == GpsSpoofPolicy.Standing.STAND_DOWN_PROXY_SPLIT ->
                    L10n.t("Now: GPS spoofing stands down in proxy or split tunneling mode.")
                !saved.enabled -> L10n.t("Now: GPS spoofing is off.")
                !mockHeld -> L10n.t(
                    "Now: on, but WayOut is not the mock location app. " +
                        "Pick WayOut in Developer options.",
                )
                Engine.phase != Engine.Phase.CONNECTED ->
                    L10n.t("Now: on, waiting for a connection.")
                Engine.exitCountry.isEmpty() ->
                    L10n.t("Now: on, waiting for the exit country to be proven.")
                CountryCoordinates.pointOf(Engine.exitCountry) == null ->
                    L10n.t("Now: on, but no point is known for the proven exit country.")
                GpsSpoof.standing == GpsSpoofPolicy.Standing.ROLE_REVOKED ->
                    L10n.t(
                        "Now: the mock location role was taken away. " +
                            "Pick WayOut again in Developer options.",
                    )
                GpsSpoof.standing == GpsSpoofPolicy.Standing.PROVIDER_FAILED ->
                    L10n.t("Now: GPS spoofing failed on this phone. Your real location stands.")
                else -> L10n.t("Now: on, applying.")
            }
            gpsStandingLine.setTextColor(palette.onSurfaceVariant)
            gpsSetupLine.text = when {
                mockHeld -> L10n.t("WayOut is the mock location app. Setup is done.")
                GpsSpoof.devOptionsEnabled(this@MainActivity) -> L10n.t(
                    "Developer options are on. Pick WayOut as the mock location app.",
                )
                else -> L10n.t(
                    "Developer options are off. Open About phone and tap Build number 7 times.",
                )
            }
            gpsSetupLine.setTextColor(
                if (mockHeld) palette.primary else palette.onSurfaceVariant,
            )
        }
        gpsStandingRefresh = { refreshGpsUi() }
        refreshGpsUi()

        // The split tunneling section: PattNG's per-app system. Its
        // preferences are read when the VPN Builder is configured, so
        // changes land on the next connection, as the note says.
        val bypassNote = TextView(this).startAligned().apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, 0)
        }
        fun markBypassNote() {
            bypassNote.text = L10n.t(if (stagedPerAppBypass) {
                "Selected apps skip WayOut and use your network directly."
            } else {
                "Only selected apps use WayOut. Others use your network directly."
            })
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
            setHapticClickListener {
                if (stagedPerAppEnabled) {
                    currentSubpage = "apps"
                    swapContent(buildAppListView())
                }
            }
        }
        appsRowRef = appsRow
        appsRow.isEnabled = stagedPerAppEnabled
        appsRow.alpha = if (stagedPerAppEnabled) 1f else 0.45f
        addPressScale(appsRow)
        appsRow.addView(
            TextView(this).startAligned().apply {
                text = L10n.t("Apps")
                textSize = DesignTokens.Type.Body
                setTextColor(palette.onSurface)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        appsRow.addView(appsStateView)
        splitBody.addView(appsRow, withTopMargin(appsRow, DesignTokens.Space.S1))
        // Recreation restore: the open section, the app picker
        // subpage and the scroll land exactly where they were.
        restoredSettings?.openSection?.let { openTitle ->
            val index = sectionTitles.indexOf(openTitle)
            if (index >= 0) {
                val body = sectionBodies[index]
                sectionOpen[body] = true
                body.visibility = View.VISIBLE
                body.alpha = 1f
                sectionChevrons[index].rotation = 180f
                sectionHeaders[index].contentDescription =
                    L10n.t(openTitle) + L10n.t(", expanded")
            }
        }
        when (restoredSettings?.subpage) {
            "apps" -> swapContent(buildAppListView())
        }
        val restoredScrollY = restoredSettings?.scrollY ?: 0
        if (restoredScrollY > 0) {
            // After the subpage swap fade, which scrolls to top.
            val scrollAtRestore = scroll.scrollY
            scroll.postDelayed({
                // Never yank: if the user already scrolled,
                // their position wins over the restore.
                if (scroll.scrollY == scrollAtRestore) {
                    scroll.scrollTo(0, restoredScrollY)
                }
            }, 600)
        }
        registerOverlay(OverlayKind.SETTINGS) {
            preservedSettings = PreservedSettings(
                language = stagedLanguage,
                routingEnabled = stagedRoutingEnabled,
                bypassLan = stagedBypassLan,
                vpnMode = stagedVpnMode,
                killSwitch = stagedKillSwitch,
                lanSharing = stagedLanSharing,
                lanAuth = stagedLanAuth,
                lanUsername = stagedLanUsername,
                lanPassword = stagedLanPassword,
                lanPort = stagedLanPort,
                theme = stagedTheme,
                pureBlack = stagedPureBlack,
                accent = stagedAccent,
                geoSource = stagedGeoSource,
                manualBypass = stagedManualBypass,
                perAppEnabled = stagedPerAppEnabled,
                perAppBypass = stagedPerAppBypass,
                perAppSet = stagedPerAppSet.toSet(),
                appSearchQuery = appSearchQuery,
                gpsEnabled = stagedGpsEnabled,
                subpage = if (currentContent !== content) currentSubpage else null,
                scrollY = scroll.scrollY,
                openSection = sectionTitles.firstOrNull { title ->
                    val index = sectionTitles.indexOf(title)
                    sectionOpen[sectionBodies[index]] == true
                },
                armedShareSnapshot = armedShareSnapshot,
            )
        }
        session.show()
    }

    /**
     * The routing data status line, honest about source and
     * age: the bundled set extracts from the APK at connect,
     * background refresh brings the saved source over it on
     * the proven road, and a source change alone replaces
     * nothing.
     */
    private fun geoStatusLine(failed: Boolean): String {
        val updatedAt = Engine.geoUpdatedAt(this)
        val date = SimpleDateFormat("d MMM yyyy", L10n.localeFor(L10n.language)).format(Date(updatedAt))
        val source = GeoAssets.SOURCES.firstOrNull { it.id == Engine.geoSource(this) }?.displayName?.let { L10n.t(it) }
            ?: Engine.geoSource(this)
        return when {
            failed && updatedAt == 0L -> "Update failed. Bundled data stands, refreshes in background. Saved source: $source, latest release."
            failed -> "Update failed. Last update $date. Saved source: $source, latest release."
            updatedAt == 0L -> "Bundled with the app, refreshes in background. Saved source: $source, latest release."
            // The saved source and the files on disk can differ
            // after a source change until an update or a connect
            // replaces them; the line does not claim otherwise.
            else -> "Updated $date. Saved source: $source, latest release. Files refresh in background."
        }
    }

    /**
     * Selector row label, logical start alignment in
     * every script (device report 2026-12-25): a weighted
     * label with default text direction aligns by its
     * first strong character, so in Persian a Persian
     * label stood at the start edge opposite the radio
     * while a Latin label (Cloudflare, VPN) aligned to
     * the trailing edge beside the radio. Locale text
     * direction plus text-start alignment pins every
     * label to the same logical start edge, radio
     * trailing, whatever script the label is written in.
     */
    private fun selectorLabel(label: String): TextView =
        TextView(this).startAligned(Gravity.CENTER_VERTICAL).apply {
            text = label
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
        }

    /**
     * The selected check at the beginning of the line
     * (user order 2026-12-21, exact shape): the chosen
     * country or entry is indented forward so space opens
     * at the line's start, and the check stands in that
     * space, first child of its row. Layout direction
     * mirrors the start edge: right in Persian, left in
     * the other languages. An unchosen row carries no
     * indent at all, its name flush at the start edge;
     * GONE, not INVISIBLE, is what hands the width back.
     * 24dp floor, wrap above it: at a large font scale
     * the glyph outgrows 24dp and the slot grows with it
     * instead of clipping the check itself.
     */
    private fun selectedCheckSlot(selected: Boolean): TextView =
        TextView(this).centerAligned().apply {
            text = "\u2713"
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            setTextColor(palette.primary)
            visibility = if (selected) View.VISIBLE else View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            minWidth = dp(24)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

    // ---------------------------------------------------------- country, saved exits, subscriptions
    // One sheet: WARP only first, then Saved, Subscriptions,
    // Automatic and a chosen country. Selection is staged in
    // the preserved country state across rotation; applying
    // it is Engine's next search, never a direct dial from
    // this screen.
    private fun showCountryDialog() {
        if (countrySheetOpen) return
        countrySheetOpen = true
        if (preservedCountry == null) {
            preservedCountry = PreservedCountry(0, false, false, null, null)
        }
        registerOverlay(OverlayKind.COUNTRY)
        // The country sheet opens at the shared default height; the
        // list scrolls inside. Dragging the handle up grows it to
        // fullscreen, dragging down shrinks and
        // then closes.
        val session = SheetSession(DesignTokens.Component.SheetDefaultFraction, DesignTokens.Component.SheetFullscreenFraction)
        val sheet = session.sheet
        sheet.addView(TextView(this).startAligned().apply {
            text = L10n.t("Exit country")
            textSize = DesignTokens.Type.SheetTitle
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        sheet.addView(TextView(this).startAligned().apply {
            text = L10n.t("Exits are tried in random order. The first that answers serves.")
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, dp(DesignTokens.Space.S1))
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(warpOnlyEntry(session))
        list.addView(savedExitsEntry(session))
        list.addView(subscriptionsEntry(session))
        list.addView(countryRow(session, null, "🌐 Automatic", "Any country. Random order, first that answers serves."))
        // Every country row loaded at once (user order
        // 2026-12-13): no Show more collapse step. Countries
        // with fewer than 10 cached configs are omitted (user
        // order 2026-12-19); the selected country stays visible
        // even below the threshold, see Countries.visible.
        val countries = Countries.visible(
            Countries.selectable(this), Engine.selectedCountryCode,
        )
        for ((country, count) in countries) {
            list.addView(
                countryRow(
                    session, country.code,
                    countryFlagLabel(
                        DesignTokens.Type.Body *
                            resources.displayMetrics.scaledDensity,
                        country.code, country.name, "  ",
                    ),
                    if (count > 0) "$count configs in list" else null,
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
            // Binary search over row tops: scanning every row on
            // every scroll change was O(rows) per frame.
            var lo = 0
            var hi = list.childCount - 1
            var firstVisibleItemIndex = 0
            while (lo <= hi) {
                val mid = (lo + hi) / 2
                if (list.getChildAt(mid).top <= scrollY) {
                    firstVisibleItemIndex = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            if (kotlin.math.abs(firstVisibleItemIndex - lastItemIndex) >= 3) {
                // Named adaptation, user order 2026-12-12: one platform
                // step stronger than Windscribe TextHandleMove.
                scroll.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                lastItemIndex = firstVisibleItemIndex
            }
        }
        session.registerEndPaddedScroll(scroll)
        sheet.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        registerOverlay(OverlayKind.COUNTRY) {
            preservedCountry = (preservedCountry
                ?: PreservedCountry(0, false, false, null, null))
                .copy(scrollY = scroll.scrollY)
        }
        session.addOnDismissed {
            countrySheetOpen = false
            unregisterOverlay(OverlayKind.COUNTRY)
        }
        session.show()
        val restoredY = preservedCountry?.scrollY ?: 0
        if (restoredY > 0) scroll.post { scroll.scrollTo(0, restoredY) }
    }


    /**
     * System bar icon appearance follows the app theme in
     * every window, main and fullscreen dialog alike. The
     * sheet and panel windows used to overwrite
     * systemUiVisibility with layout flags only, dropping
     * the light-bar flags, so white icons stood on the
     * light fullscreen sheet (device video 2026-12-25).
     * One road: layout flags plus light icons exactly
     * when the theme is light, dark icons never forced
     * on a dark theme.
     */
    private fun applySystemBarAppearance(target: Window) {
        // Icon contrast follows the standing theme on
        // every window, main, sheet and panel alike, so
        // the transparent bars over a scrim never flip
        // glyph color against the surface beneath them.
        // The platform controller road on API 30 and up;
        // assigning deprecated systemUiVisibility there
        // reset layout flags other code had set.
        // Reading decorView first installs the decor:
        // PhoneWindow.getInsetsController dereferences it
        // directly, and the main window calls this from
        // onCreate before setContentView, so the bare
        // controller read crashed every launch with a
        // NullPointerException inside PhoneWindow (device
        // logcat 2026-12-25, five identical fatals).
        val decor = target.decorView
        if (Build.VERSION.SDK_INT >= 29) {
            // No platform contrast scrim behind the
            // transparent navigation bar on any window:
            // the scrim read as the bottom band hiding
            // content (device report 2026-12-25).
            target.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val controller = target.insetsController
            val lightBars = if (!darkMode) {
                android.view.WindowInsetsController
                    .APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController
                        .APPEARANCE_LIGHT_NAVIGATION_BARS
            } else {
                0
            }
            controller?.setSystemBarsAppearance(
                lightBars,
                android.view.WindowInsetsController
                    .APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController
                        .APPEARANCE_LIGHT_NAVIGATION_BARS,
            )
            return
        }
        @Suppress("DEPRECATION")
        var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        if (!darkMode) {
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        @Suppress("DEPRECATION")
        decor.systemUiVisibility = flags
    }

    /**
     * The one submenu opening road (user order 2026-12-17):
     * every submenu body, country Saved exits and
     * Subscriptions and the settings sections alike, expands
     * and collapses by animating its real height with the
     * content fading, expand on the emphasized curve at
     * medium2 and collapse on the accelerate curve at
     * medium1, the M3 ladder. The country submenus used to flip
     * visibility instantly with only the chevron turning,
     * which read as no animation at all. Animators off means
     * the instant flip, as everywhere else.
     */
    private fun animateSubmenuBody(
        body: LinearLayout,
        open: Boolean,
    ) {
        // Settled no-op: re-asking for the standing state
        // must not flash height or alpha.
        if (submenuOpen[body] == open && !submenuAnimators.containsKey(body)) {
            if (open && body.visibility == View.VISIBLE &&
                body.layoutParams.height == LinearLayout.LayoutParams.WRAP_CONTENT
            ) return
            if (!open && body.visibility == View.GONE) return
        }
        submenuOpen[body] = open
        submenuAnimators.remove(body)?.cancel()
        body.animate().cancel()
        // Clipped reveal wrapper (device video 2026-12-25):
        // animating the body's own exact height made
        // LinearLayout remeasure and squash every child
        // into the shrinking height each frame, rows
        // overlapping and shaking like a cold. The body
        // now stands at its full settled height inside a
        // clipping wrapper, and only the wrapper height
        // animates, so children never remeasure, squash
        // or move; the reveal edge alone travels.
        val wrapper = submenuWrapper(body)
        // Silent here by design (user order 2026-12-25):
        // the tap that opened or closed this card already
        // played the main button haptic in
        // setHapticClickListener, and secondary closes
        // riding another entry opening must not buzz again.
        if (!ValueAnimator.areAnimatorsEnabled()) {
            body.visibility = if (open) View.VISIBLE else View.GONE
            body.layoutParams.height = LinearLayout.LayoutParams.WRAP_CONTENT
            body.alpha = 1f
            wrapper.layoutParams.height =
                LinearLayout.LayoutParams.WRAP_CONTENT
            wrapper.requestLayout()
            return
        }
        if (open) {
            body.visibility = View.VISIBLE
            val parent = wrapper.parent as? View
            val parentWidth = if (parent == null) 0 else {
                val lp = wrapper.layoutParams as? ViewGroup.MarginLayoutParams
                (parent.width - parent.paddingStart - parent.paddingEnd -
                    (lp?.marginStart ?: 0) - (lp?.marginEnd ?: 0))
                    .coerceAtLeast(0)
            }
            // Exact final width, never AT_MOST: measuring a
            // wrap-width body at most the parent width lets
            // weighted columns wrap taller than the width
            // they finally lay out at, so the animator
            // overshoots the real height and the end-of-
            // animation WRAP_CONTENT snap hiccups back down
            // (device video 2026-12-25).
            body.layoutParams.width =
                FrameLayout.LayoutParams.MATCH_PARENT
            body.measure(
                if (parentWidth > 0) {
                    View.MeasureSpec.makeMeasureSpec(
                        parentWidth, View.MeasureSpec.EXACTLY,
                    )
                } else {
                    View.MeasureSpec.makeMeasureSpec(
                        0, View.MeasureSpec.UNSPECIFIED,
                    )
                },
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            val target = body.measuredHeight
            val from = if (wrapper.height > 0 &&
                wrapper.layoutParams.height > 0
            ) {
                wrapper.height
            } else {
                0
            }
            // Body pinned at settled height for the whole
            // reveal; wrapper clips it.
            body.layoutParams.height = target
            wrapper.layoutParams.height = from
            val animator = ValueAnimator.ofInt(from, target).apply {
                // Proportional to the remaining travel: a
                // reopen from half height at the full
                // token crawled while the chevron, also
                // full-token, finished out of sync.
                duration = if (target > 0) {
                    (DesignTokens.Motion.ExpandMs *
                        kotlin.math.abs(target - from) / target)
                        .coerceAtLeast(80L)
                } else {
                    DesignTokens.Motion.ExpandMs
                }
                interpolator = DesignTokens.Motion.emphasized()
                val startAlpha = body.alpha
                addUpdateListener { anim ->
                    wrapper.layoutParams.height =
                        (anim.animatedValue as Int).coerceIn(
                            minOf(from, target), maxOf(from, target),
                        )
                    body.alpha = startAlpha +
                        (1f - startAlpha) * anim.animatedFraction
                    wrapper.requestLayout()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (submenuAnimators[body] !== this@apply) return
                        submenuAnimators.remove(body)
                        if (submenuOpen[body] == true) {
                            body.layoutParams.height =
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            wrapper.layoutParams.height =
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            body.alpha = 1f
                            wrapper.requestLayout()
                        }
                    }
                })
            }
            submenuAnimators[body] = animator
            animator.start()
        } else {
            val from = wrapper.height
            // Pin the body at its standing height so the
            // closing clip never squashes children either.
            if (body.height > 0) body.layoutParams.height = body.height
            val animator = ValueAnimator.ofInt(from, 0).apply {
                duration = if (body.height > 0) {
                    (DesignTokens.Motion.CollapseMs * from /
                        body.height.coerceAtLeast(1))
                        .coerceAtLeast(80L)
                } else {
                    DesignTokens.Motion.CollapseMs
                }
                interpolator = DesignTokens.Motion.emphasizedAccelerate()
                val startAlpha = body.alpha
                addUpdateListener { anim ->
                    wrapper.layoutParams.height =
                        (anim.animatedValue as Int).coerceIn(0, from)
                    body.alpha = startAlpha * (1f - anim.animatedFraction)
                    wrapper.requestLayout()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (submenuAnimators[body] !== this@apply) return
                        submenuAnimators.remove(body)
                        if (submenuOpen[body] == false) {
                            body.visibility = View.GONE
                            body.layoutParams.height =
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            wrapper.layoutParams.height =
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            body.alpha = 1f
                            wrapper.requestLayout()
                        }
                    }
                })
            }
            submenuAnimators[body] = animator
            animator.start()
        }
    }

    /**
     * The clipping reveal wrapper for one submenu body,
     * created once and standing thereafter: it takes the
     * body's place, index, margins and weight in the
     * parent, and the body rides inside it top-aligned
     * at full width. Settled, the wrapper wraps the body
     * exactly, so layout, scroll and touch are unchanged.
     */
    private fun submenuWrapper(body: LinearLayout): FrameLayout {
        submenuWrappers[body]?.let { standing ->
            if (body.parent === standing) return standing
        }
        val parent = body.parent as? ViewGroup
            ?: return FrameLayout(this).apply {
                clipChildren = true
                addView(body)
            }.also { submenuWrappers[body] = it }
        val index = parent.indexOfChild(body)
        val oldLp = body.layoutParams
        parent.removeView(body)
        val wrapper = FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
        }
        val wrapperLp: ViewGroup.LayoutParams = when (oldLp) {
            is LinearLayout.LayoutParams -> LinearLayout.LayoutParams(
                oldLp.width, oldLp.height, oldLp.weight,
            ).apply {
                setMargins(oldLp.leftMargin, oldLp.topMargin,
                    oldLp.rightMargin, oldLp.bottomMargin)
                marginStart = oldLp.marginStart
                marginEnd = oldLp.marginEnd
                gravity = oldLp.gravity
            }
            is ViewGroup.MarginLayoutParams -> ViewGroup.MarginLayoutParams(
                oldLp.width, oldLp.height,
            ).apply {
                setMargins(oldLp.leftMargin, oldLp.topMargin,
                    oldLp.rightMargin, oldLp.bottomMargin)
                marginStart = oldLp.marginStart
                marginEnd = oldLp.marginEnd
            }
            else -> ViewGroup.LayoutParams(oldLp.width, oldLp.height)
        }
        parent.addView(wrapper, index, wrapperLp)
        wrapper.addView(
            body,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )
        submenuWrappers[body] = wrapper
        return wrapper
    }

    /**
     * WARP only, first in the sheet, above Saved exits: the
     * Saved header shape copied, select area and chevron
     * apart. Tapping the header's select area chooses WARP
     * only and dismisses; the chevron opens the explanation
     * and the preferred protocol rows. A protocol row sets
     * the preference first, then selects WARP only and
     * dismisses, so a live switch in Engine reads the new
     * preference, never the one it replaces.
     */
    private fun warpOnlyEntry(session: SheetSession): View {
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPaddingRelative(dp(DesignTokens.Space.S2), 0, 0, dp(DesignTokens.Space.S1))
        }
        body.addView(TextView(this).startAligned().apply {
            text = L10n.t(
                "Traffic leaves through WARP alone, with no chained exit config. " +
                    "WARP replaces your IP with a Cloudflare IP that represents " +
                    "your approximate location, so the exit country cannot be chosen. " +
                    "Your preferred protocol is tried first, and the others follow " +
                    "if it cannot carry the traffic.",
            )
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.2f)
            setPadding(dp(DesignTokens.Space.S1), dp(8), dp(DesignTokens.Space.S1), dp(8))
        })
        body.addView(TextView(this).startAligned().apply {
            text = L10n.t("Preferred protocol")
            textSize = DesignTokens.Type.Small
            typeface = rajdhaniBold
            setTextColor(palette.onSurfaceVariant)
            setPadding(dp(DesignTokens.Space.S1), dp(8), dp(DesignTokens.Space.S1), 0)
        })
        val preferred = Engine.warpProtocol(this)
        val protocols = listOf(
            Engine.WarpProtocol.AUTOMATIC to "Automatic",
            Engine.WarpProtocol.MASQUE_H2 to "MASQUE h2",
            Engine.WarpProtocol.MASQUE_H3 to "MASQUE h3",
            Engine.WarpProtocol.WIREGUARD to "WireGuard",
        )
        for ((protocol, label) in protocols) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                setPadding(dp(DesignTokens.Space.S1), dp(8), dp(DesignTokens.Space.S1), dp(8))
                val states = StateListDrawable()
                states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                background = states
                contentDescription = ((label as? String)?.let { L10n.t(it) }
                ?: label.toString()) +
                    if (preferred == protocol) L10n.t(", selected") else ""
                setHapticClickListener {
                    Engine.setWarpProtocol(this@MainActivity, protocol)
                    Engine.setCountry(this@MainActivity, Engine.WARP_CODE)
                    session.dismiss()
                    refresh()
                }
            }
            addPressScale(row)
            row.addView(selectedCheckSlot(preferred == protocol))
            // The founded selector label, never a hand
            // rolled one: MASQUE h2, MASQUE h3 and
            // WireGuard are Latin in every language, and a
            // weighted label with default direction aligns
            // by its first strong character, so in Persian
            // they hugged the left edge while Automatic
            // stood at the right (device screenshot
            // 2026-12-28). selectorLabel rides startAligned,
            // so every
            // protocol stands at the logical start beside
            // its check, right in Persian, left elsewhere.
            row.addView(
                selectorLabel(L10n.t(label)),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            body.addView(row)
        }

        // Gaming mode (user orders 2026-12-28): inside the
        // WARP-only expansion only. No game identification,
        // catalog, launcher offer or app picker. The switch
        // persists at once and keeps the sheet open, so the
        // quality line stands in the same place; optimization
        // is automatic only when the road measures poor, with
        // no separate button (user rulings 2026-12-28);
        // it selects WARP-only when turning on and keeps
        // WARP-only selected when turning off. Preferred
        // protocol rows above stay priority only.
        body.addView(TextView(this).startAligned().apply {
            text = L10n.t("Gaming")
            textSize = DesignTokens.Type.Small
            typeface = rajdhaniBold
            setTextColor(palette.onSurfaceVariant)
            setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), 0)
        })
        body.addView(TextView(this).startAligned().apply {
            // No split tunneling sentence: preserving the
            // saved split settings is the default behavior,
            // and a removed override takes its explanation
            // with it (Arman, 2026-12-29). The joined
            // string must match its translation key
            // exactly; a comma where the key held a period
            // left this paragraph English in Persian.
            text = L10n.t(
                "Traffic goes through WARP alone. " +
                    "Background refreshes wait. The road is " +
                    "measured with UDP, and a better protocol is tried " +
                    "automatically only when it measures poor.",
            )
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.2f)
            setPadding(dp(DesignTokens.Space.S1), dp(8), dp(DesignTokens.Space.S1), dp(4))
        })
        var syncingGamingSwitch = false
        val gamingSwitch = paletteSwitch(Engine.gamingMode(this)) { enabled ->
            if (!syncingGamingSwitch) {
                Engine.setGamingMode(this@MainActivity, enabled)
                refresh()
            }
        }
        body.addView(
            switchRow("Gaming mode", gamingSwitch).apply {
                setPadding(dp(DesignTokens.Space.S1), dp(4), dp(DesignTokens.Space.S1), dp(4))
            },
        )
        val gamingStatus = TextView(this).startAligned().apply {
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.2f)
            setPadding(dp(DesignTokens.Space.S1), dp(4), dp(DesignTokens.Space.S1), dp(4))
            visibility = View.GONE
        }
        body.addView(gamingStatus)
        fun syncGamingRow() {
            val gaming = Engine.gamingMode(this@MainActivity)
            if (gamingSwitch.isChecked != gaming) {
                syncingGamingSwitch = true
                gamingSwitch.isChecked = gaming
                syncingGamingSwitch = false
            }
            val quality = Engine.gamingQuality
            val status = when {
                Engine.gamingSearchStatus.isNotEmpty() ->
                    Engine.gamingSearchStatus
                quality != null -> {
                    val q = quality.quality
                    "WARP UDP quality ${q.word.name.lowercase()}: " +
                        "${quality.carrierLabel}, ${q.medianMs} ms, " +
                        "${q.lossPercent}% loss, jitter ${q.jitterMs} ms"
                }
                gaming -> "WARP UDP quality not measured yet"
                else -> ""
            }
            gamingStatus.text = L10n.t(status)
            gamingStatus.visibility =
                if (status.isEmpty()) View.GONE else View.VISIBLE
        }
        gamingSheetSync = { syncGamingRow() }
        syncGamingRow()
        val chevron = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron)
            setColorFilter(palette.onSurfaceVariant)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Full)
            contentDescription = L10n.t("Show WARP only options")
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
        texts.addView(TextView(this).startAligned().apply {
            text = L10n.t("WARP only")
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        texts.addView(TextView(this).startAligned().apply {
            text = L10n.t("No exit config. Straight through WARP.")
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        })
        texts.setHapticClickListener {
            Engine.setCountry(this@MainActivity, Engine.WARP_CODE)
            session.dismiss()
            refresh()
        }
        header.addView(
            selectedCheckSlot(Engine.selectedCountryCode == Engine.WARP_CODE),
        )
        header.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        chevron.setHapticClickListener {
            val opening = submenuOpen[body] != true &&
                body.visibility != View.VISIBLE || submenuOpen[body] == false
            animateSubmenuBody(body, opening)
            preservedCountry = preservedCountry?.copy(warpExpanded = opening)
            chevron.contentDescription = L10n.t(
                if (opening) "Hide WARP only options" else "Show WARP only options"
            )
            chevron.animate().rotation(if (opening) 180f else 0f)
                        .setDuration(
                            // Proportional to the turn left,
                            // in sync with the body reveal.
                            ((if (opening) {
                                DesignTokens.Motion.ExpandMs
                            } else {
                                DesignTokens.Motion.CollapseMs
                            }) * kotlin.math.abs(
                                (if (opening) 180f else 0f) -
                                    chevron.rotation,
                            ) / 180f).toLong().coerceAtLeast(80L),
                        )
                .setInterpolator(
                    if (opening) DesignTokens.Motion.emphasized()
                    else DesignTokens.Motion.emphasizedAccelerate(),
                ).start()
        }
        header.addView(chevron, LinearLayout.LayoutParams(dp(DesignTokens.Component.MinTouchDp), dp(DesignTokens.Component.MinTouchDp)))
        container.addView(header)
        container.addView(body)
        if (preservedCountry?.warpExpanded == true) {
            body.visibility = View.VISIBLE
            chevron.rotation = 180f
            chevron.contentDescription = L10n.t("Hide WARP only options")
        }
        return container
    }

    /**
     * Saved exits, above Automatic: an openable entry listing every
     * starred exit with an X to remove it. Tapping the header's
     * select area chooses Saved exits, so the pool becomes exactly
     * the starred configs; the chevron opens and closes the list.
     */
    private fun savedExitsEntry(session: SheetSession): View {
        var lastRemovedSaved: SavedExits.Saved? =
            preservedCountry?.lastRemovedSaved
        var lastRemovedWasExactSaved =
            preservedCountry?.lastRemovedWasExactSaved == true
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPaddingRelative(dp(DesignTokens.Space.S2), 0, 0, dp(DesignTokens.Space.S1))
        }
        fun renderBody() {
            body.removeAllViews()
            val saved = SavedExits.all(this)
            lastRemovedSaved?.let { removed ->
                body.addView(TextView(this).centerAligned().apply {
                    text = L10n.t("Removed saved exit. Undo")
                    textSize = DesignTokens.Type.Body
                    typeface = rajdhaniBold
                    minHeight = dp(DesignTokens.Component.MinTouchDp)
                    setTextColor(palette.primary)
                    contentDescription = L10n.t("Undo removing saved exit")
                    setHapticClickListener {
                        if (!SavedExits.isStarred(this@MainActivity, removed.raw)) {
                            SavedExits.toggleStar(this@MainActivity, removed)
                        }
                        if (lastRemovedWasExactSaved &&
                            SavedExits.isStarred(
                                this@MainActivity, removed.raw,
                            )
                        ) {
                            Engine.pickSavedExact(
                                this@MainActivity, removed.raw,
                            )
                        }
                        lastRemovedSaved = null
                        lastRemovedWasExactSaved = false
                        preservedCountry = preservedCountry?.copy(
                            lastRemovedSaved = null,
                            lastRemovedWasExactSaved = false,
                        )
                        Engine.onFavoritesChanged()
                        renderBody()
                        refresh()
                    }
                })
            }
            if (saved.isEmpty()) {
                body.addView(TextView(this).startAligned().apply {
                    text = L10n.t("No saved exits yet. Tap the star on a connected exit to save it.")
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
                    contentDescription = L10n.t("Use this saved exit")
                    // Exact pick: this starred config is
                    // the standing selection, checked and
                    // proven live or at every next connect,
                    // across disconnect and process restart.
                    // Header still selects the whole saved
                    // pool. X keeps removal.
                    setHapticClickListener {
                        Engine.pickSavedExact(this@MainActivity, entry.raw)
                        session.dismiss()
                        refresh()
                    }
                }
                addPressScale(row)
                val countryName = if (entry.country.isNotEmpty()) Countries.nameOf(entry.country) else ""
                row.addView(
                    selectedCheckSlot(
                        Engine.selectedCountryCode ==
                            Engine.SAVED_CODE &&
                            SavedExits.exactPick(this) == entry.raw
                    ),
                )
                row.addView(
                    TextView(this).startAligned().apply {
                        textSize = DesignTokens.Type.Body
                        // Logical start in every script: an
                        // IP-only label is Latin digits and
                        // must not hug the trailing edge in
                        // Persian (same family as the WARP
                        // protocol rows, 2026-12-28).
                        text = isolateFlagLabel(countryFlagLabel(
                            this, entry.country,
                            listOf(countryName, entry.exitIp)
                                .filter { it.isNotEmpty() }
                                .joinToString("  "),
                            "  ",
                        ))
                        setTextColor(palette.onSurface)
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
                row.addView(TextView(this).centerAligned().apply {
                    text = "\u2715"
                    textSize = DesignTokens.Type.Body
                    minWidth = dp(DesignTokens.Component.MinTouchDp)
                    minHeight = dp(DesignTokens.Component.MinTouchDp)
                    setTextColor(palette.onSurfaceVariant)
                    contentDescription = L10n.t("Remove from saved exits")
                    setHapticClickListener {
                        val wasExactSavedSelection =
                            Engine.selectedCountryCode ==
                                Engine.SAVED_CODE &&
                                SavedExits.exactPick(
                                    this@MainActivity,
                                ) == entry.raw
                        lastRemovedSaved = entry
                        lastRemovedWasExactSaved =
                            wasExactSavedSelection
                        preservedCountry = preservedCountry?.copy(
                            lastRemovedSaved = entry,
                            lastRemovedWasExactSaved =
                                wasExactSavedSelection,
                        )
                        val wasPool =
                            Engine.selectedCountryCode == Engine.SAVED_CODE
                        SavedExits.remove(this@MainActivity, entry.raw)
                        if (wasExactSavedSelection) {
                            // The chosen config is gone: clear
                            // to Automatic for the next
                            // connection, never silently revert
                            // to the whole Saved pool and pick
                            // another saved exit at random.
                            // Undo above restores star and
                            // exact selection together.
                            Engine.clearSavedExactSelectionToAutomatic(
                                this@MainActivity,
                                "exact saved exit removed",
                            )
                        } else if (wasPool &&
                            SavedExits.all(this@MainActivity).isEmpty()
                        ) {
                            // Founded safe fallback, kept and
                            // named: removing the last saved
                            // exit while the Saved pool is
                            // selected falls back to Automatic
                            // instead of an empty pool.
                            Engine.setCountry(this@MainActivity, null)
                        }
                        Engine.onFavoritesChanged()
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
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Full)
            contentDescription = L10n.t("Show saved exits")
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
        texts.addView(TextView(this).startAligned().apply {
            text = L10n.t("⭐ Saved exits")
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        texts.addView(TextView(this).startAligned().apply {
            text = L10n.t("Starred exits only, checked first")
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        })
        texts.setHapticClickListener {
            Engine.setCountry(this@MainActivity, Engine.SAVED_CODE)
            session.dismiss()
            refresh()
        }
        header.addView(
            // Pool check only: an exact saved row carries
            // its own check, the header never claims the
            // whole pool was chosen beside it. Same shape
            // as the whole-subscription row.
            selectedCheckSlot(
                Engine.selectedCountryCode == Engine.SAVED_CODE &&
                    SavedExits.exactPick(this) == null
            ),
        )
        header.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        chevron.setHapticClickListener {
            val opening = submenuOpen[body] != true &&
                body.visibility != View.VISIBLE || submenuOpen[body] == false
            if (opening) renderBody()
            animateSubmenuBody(body, opening)
            preservedCountry = preservedCountry?.copy(savedExpanded = opening)
            chevron.contentDescription = L10n.t(
                if (opening) "Hide saved exits" else "Show saved exits"
            )
            chevron.animate().rotation(if (opening) 180f else 0f)
                        .setDuration(
                            // Proportional to the turn left,
                            // in sync with the body reveal.
                            ((if (opening) {
                                DesignTokens.Motion.ExpandMs
                            } else {
                                DesignTokens.Motion.CollapseMs
                            }) * kotlin.math.abs(
                                (if (opening) 180f else 0f) -
                                    chevron.rotation,
                            ) / 180f).toLong().coerceAtLeast(80L),
                        )
                .setInterpolator(
                    if (opening) DesignTokens.Motion.emphasized()
                    else DesignTokens.Motion.emphasizedAccelerate(),
                ).start()
        }
        header.addView(chevron, LinearLayout.LayoutParams(dp(DesignTokens.Component.MinTouchDp), dp(DesignTokens.Component.MinTouchDp)))
        container.addView(header)
        container.addView(body)
        if (preservedCountry?.savedExpanded == true) {
            renderBody()
            body.visibility = View.VISIBLE
            chevron.rotation = 180f
            chevron.contentDescription = L10n.t("Hide saved exits")
        }
        return container
    }

    // ------------------------------------------------------- subscriptions

    // The add dialog's blank, waiting on the scanner's result
    // (PattNG's SCAN_RESULT contract). Cleared when filled.
    private var pendingScanTarget: EditText? = null
    private var addSubscriptionBlank: EditText? = null
    // Subscription ids with a manual refresh running, so the
    // row button dims and cannot double-fire across re-renders.
    private val refreshingSubscriptionIds = HashSet<String>()
    private val reqQrScan = 43

    // Display name of the selected SUB:/ONE: pool, cached by code:
    // refresh() runs on a cadence and must not re-read the store.
    private var subLabelCode: String? = null
    private var subLabelName: String? = null

    /**
     * The selected subscription or single config's name, when the
     * pool code is SUB:<id> or ONE:<id>; null for every other pool.
     * A code whose entry is gone reads honestly as removed,
     * never masked as a live Subscriptions pool, never as the
     * raw code and never dressed up as Automatic.
     */
    private fun subscriptionLabel(): String? {
        val code = Engine.selectedCountryCode ?: return null
        if (!code.startsWith("SUB:") && !code.startsWith("ONE:")) return null
        if (code == subLabelCode) return subLabelName
        val id = code.substringAfter(':')
        val name = Subscriptions.all(this).firstOrNull { it.id == id }?.name
            ?: if (code.startsWith("ONE:")) "Removed config" else "Removed subscription"
        subLabelCode = code
        subLabelName = name
        return name
    }

    /**
     * Country-card label for the Saved selection: the pool
     * alone reads Saved exits; a standing exact row names
     * that one config beside it, so reopening the app shows
     * the exact choice, not merely the pool. Dynamic country,
     * IP ride an isolate, logical start alignment
     * is the card's own, and no new string is introduced.
     */
    private fun savedSelectionLabel(): String {
        val exact = SavedExits.exactPick(this)
            ?: return L10n.t("Saved exits")
        val entry = SavedExits.all(this)
            .firstOrNull { it.raw == exact }
            ?: return L10n.t("Saved exits")
        val detail = listOf(
            if (entry.country.isNotEmpty()) {
                Countries.nameOf(entry.country)
            } else {
                ""
            },
            entry.exitIp,
        ).filter { it.isNotEmpty() }
            .joinToString("  ")
        return if (detail.isEmpty()) {
            L10n.t("Saved exits")
        } else {
            L10n.t("Saved exits") + " \u00b7 " +
                L10n.isolate(detail)
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, L10n.t(text), Toast.LENGTH_SHORT).show()
    }

    /**
     * Subscriptions, between Saved exits and Automatic: an openable
     * entry holding the user's own subscription links, pasted
     * lists and single configs. The plus before the chevron opens
     * the add dialog; the header text and the chevron both open
     * and close the list, since there is no one Subscriptions
     * pool for a header tap to select. Each subscription and
     * pasted list is its own card in the settings sections'
     * shape (user order 2026-12-21, after the old row crowded
     * check, chevron, refresh, switch and X beside the name and
     * clipped the name out of view in Persian): first line the
     * name over its count and host, the selected check and the
     * open chevron; second line three chips, refresh, the auto
     * update toggle and remove. The card header tap selects
     * that subscription as the pool, the chevron expands the
     * contained configs inside the card in this same sheet,
     * phone and tablet alike, no layout fork, and tapping one
     * contained config picks exactly that config solely,
     * PattNG's server row inside its group. A single config
     * keeps its plain row and picks exactly that config. A URL
     * subscription refreshes by hand and auto updates every 12
     * hours while its toggle stands on; a pasted list keeps
     * both chips dimmed and says plainly it has no link to
     * update. One detail stands open at a time and its rows
     * render a page at a time, every config reachable by Show
     * more, so a list of thousands never builds thousands of
     * views at once.
     */
    private fun subscriptionsEntry(session: SheetSession): View {
        var armedRemoveId: String? = preservedCountry?.armedRemoveId
        var openSubscriptionId: String? = preservedCountry?.openSubscriptionId
        var openSubscriptionShown: Int =
            (preservedCountry?.openSubscriptionShown ?: 200).coerceAtLeast(200)
        var openDetailView: LinearLayout? = null
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            // No start indent: the subscription cards stand
            // flush at the sheet's content edge like the
            // settings cards in their panel, and the width
            // the indent took goes to the name and the chips.
            setPaddingRelative(0, 0, 0, dp(DesignTokens.Space.S1))
        }
        val headerCheck = selectedCheckSlot(false)
        fun renderBody(): LinearLayout? {
            body.removeAllViews()
            openDetailView = null
            val entries = Subscriptions.all(this)
            val code = Engine.selectedCountryCode
            headerCheck.visibility =
                if (code != null && (code.startsWith("SUB:") || code.startsWith("ONE:"))) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            if (entries.isEmpty()) {
                body.addView(TextView(this).startAligned().apply {
                    text = L10n.t("Nothing here yet. Tap + to add a subscription link, a list of configs, or a single config.")
                    textSize = DesignTokens.Type.Detail
                    setTextColor(palette.onSurfaceVariant)
                    setPadding(dp(DesignTokens.Space.S1), dp(8), dp(DesignTokens.Space.S1), dp(8))
                })
                return null
            }
            // One removal road for the single row's X and the
            // subscription card's Remove chip: first tap arms,
            // second tap removes, exactly as before.
            fun removeEntry(entry: Subscriptions.Entry, entryCode: String) {
                if (armedRemoveId != entry.id) {
                    armedRemoveId = entry.id
                    preservedCountry = preservedCountry?.copy(
                        armedRemoveId = entry.id,
                    )
                    renderBody()
                    return
                }
                armedRemoveId = null
                preservedCountry = preservedCountry?.copy(
                    armedRemoveId = null,
                )
                val wasSelected = Engine.selectedCountryCode == entryCode
                if (openSubscriptionId == entry.id) {
                    openSubscriptionId = null
                    preservedCountry = preservedCountry?.copy(
                        openSubscriptionId = null,
                    )
                }
                Subscriptions.remove(this@MainActivity, entry.id)
                // Founded safe fallback, kept and named:
                // removing the selected pool falls back to
                // Automatic instead of leaving a dangling
                // pool code pointing at a deleted entry.
                if (wasSelected &&
                    Engine.selectedCountryCode == entryCode
                ) {
                    Engine.setCountry(this@MainActivity, null)
                }
                subLabelCode = null
                renderBody()
                refresh()
            }
            // One action chip in the speed sheet's chip shape:
            // Detail bold centered on a full-round fill, the
            // 48dp touch floor, press scale. The label wraps
            // instead of clipping, so a narrow phone and a
            // large font grow the chip row's height and never
            // cut a word off. The icon rides at the label's
            // start edge, which mirrors in Persian.
            fun actionChip(
                label: String,
                iconRes: Int?,
                textColor: Int,
                normalColor: Int,
                pressedColor: Int,
                description: String,
                onClick: () -> Unit,
            ): TextView {
                val chip = TextView(this).centerAligned().apply {
                    text = label
                    textSize = DesignTokens.Type.Detail
                    typeface = rajdhaniBold
                    minHeight = dp(DesignTokens.Component.MinTouchDp)
                    // Wrap to at most two lines, never clip a
                    // word and never grow into a tall circle:
                    // the row gives wider labels wider chips
                    // (chipWeight below), so two lines is the
                    // worst case even at large font.
                    maxLines = 2
                    setPadding(
                        dp(DesignTokens.Space.S1), dp(6),
                        dp(DesignTokens.Space.S1), dp(6),
                    )
                    setTextColor(textColor)
                    val states = StateListDrawable()
                    states.addState(
                        intArrayOf(android.R.attr.state_pressed),
                        rounded(pressedColor, DesignTokens.Radius.Full),
                    )
                    states.addState(
                        intArrayOf(),
                        rounded(normalColor, DesignTokens.Radius.Full),
                    )
                    background = states
                    contentDescription = description
                    if (iconRes != null) {
                        val icon = getDrawable(iconRes)?.mutate()?.apply {
                            setTint(textColor)
                            setBounds(0, 0, dp(18), dp(18))
                        }
                        if (icon != null) {
                            setCompoundDrawablesRelative(icon, null, null, null)
                            compoundDrawablePadding = dp(4)
                        }
                    }
                    setHapticClickListener { onClick() }
                }
                addPressScale(chip)
                return chip
            }
            // Intelligent chip widths (user screenshot
            // 2026-12-21: equal thirds plus an On line made
            // the auto chip a giant blue circle). Each
            // chip's share of the row is proportional to
            // its measured label, icon and padding, in
            // the active language and font scale, clamped
            // so a short Remove never starves and a long
            // Auto update never swallows the row. The
            // label then wraps inside a width that fits
            // its words instead of stacking three lines
            // in a narrow third.
            fun chipWeight(chip: TextView): Float {
                val labelWidth = chip.paint.measureText(chip.text.toString())
                val iconWidth = chip.compoundDrawablesRelative
                    .filterNotNull()
                    .sumOf { it.bounds.width() + chip.compoundDrawablePadding }
                val desired = labelWidth + iconWidth +
                    chip.paddingStart + chip.paddingEnd
                return desired.coerceIn(dp(76).toFloat(), dp(240).toFloat())
            }
            for (entry in entries) {
                val entryCode = when (entry.kind) {
                    Subscriptions.Kind.SUB -> "SUB:${entry.id}"
                    Subscriptions.Kind.SINGLE -> "ONE:${entry.id}"
                }
                if (entry.kind == Subscriptions.Kind.SINGLE) {
                    // A single config keeps its plain row: name,
                    // detail, check and X never crowded it.
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                        setPadding(dp(DesignTokens.Space.S1), dp(8), dp(DesignTokens.Space.S1), dp(8))
                        val states = StateListDrawable()
                        states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                        states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                        background = states
                        contentDescription = L10n.t("Use this config") +
                            " " + L10n.isolate(entry.name) +
                            if (code == entryCode) L10n.t(", selected") else ""
                        setHapticClickListener {
                            Engine.pickSubscriptionConfig(this@MainActivity, entry.id)
                            subLabelCode = null
                            session.dismiss()
                            refresh()
                        }
                    }
                    addPressScale(row)
                    val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    texts.addView(TextView(this).startAligned().apply {
                        textSize = DesignTokens.Type.Body
                        // External names are usually Latin:
                        // pin logical start so they stand
                        // beside the check in Persian too,
                        // never at the trailing edge.
                        text = isolateFlagLabel(iranFlagSpanned(this, entry.name))
                        setTextColor(palette.onSurface)
                        fitText(DesignTokens.Type.Body, lines = 2)
                    })
                    if (entry.detail.isNotEmpty()) {
                        texts.addView(TextView(this).startAligned().apply {
                            text = entry.detail
                            textSize = DesignTokens.Type.Small
                            setTextColor(palette.onSurfaceVariant)
                            fitText(DesignTokens.Type.Small)
                        })
                    }
                    row.addView(selectedCheckSlot(code == entryCode))
                    row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    val armed = armedRemoveId == entry.id
                    row.addView(TextView(this).centerAligned().apply {
                        text = if (armed) L10n.t("Remove?") else "\u2715"
                        textSize = DesignTokens.Type.Body
                        typeface = if (armed) rajdhaniBold else null
                        minWidth = dp(DesignTokens.Component.MinTouchDp)
                        minHeight = dp(DesignTokens.Component.MinTouchDp)
                        setTextColor(if (armed) palette.error else palette.onSurfaceVariant)
                        contentDescription = L10n.t(
                            if (armed) "Confirm removing " + entry.name
                            else "Remove " + entry.name
                        )
                        setHapticClickListener { removeEntry(entry, entryCode) }
                    })
                    body.addView(row)
                    continue
                }
                // Each subscription is its own card in the
                // settings sections' exact shape: filled
                // surface, hairline border, large radius, a
                // 56dp header and the chevron in its circle.
                // The selected card's border turns primary, so
                // the state reads even before the check. First
                // line: the name with its count and host under
                // it, the check at the line's beginning when chosen,
                // and the open button. Second
                // line: three chips, refresh, the auto update
                // toggle and remove. The old single row packed
                // all of that beside the name and clipped the
                // name out of view in Persian (user screenshot
                // 2026-12-21); the name now owns its line and
                // wraps to a second line before it ellipsizes.
                val selected = code == entryCode
                val entryContainer = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(
                        palette.surfaceContainer, DesignTokens.Radius.Card,
                        if (selected) palette.primary else palette.outlineVariant,
                    )
                }
                val headerRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56)
                    setPadding(
                        dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1),
                        dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S1),
                    )
                    val states = StateListDrawable()
                    states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
                    states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
                    background = states
                    contentDescription = L10n.t("Use this subscription") +
                        " " + L10n.isolate(entry.name) +
                        if (selected) L10n.t(", selected") else ""
                    // The header tap still selects the whole
                    // pool, as the row tap did; the chevron and
                    // the chips consume their own taps.
                    setHapticClickListener {
                        Engine.selectSubscription(this@MainActivity, entry.id)
                        subLabelCode = null
                        session.dismiss()
                        refresh()
                    }
                }
                addPressScale(headerRow)
                val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(TextView(this).startAligned().apply {
                    text = isolateFlagLabel(iranFlagSpanned(this, entry.name))
                    textSize = DesignTokens.Type.Body
                    typeface = rajdhaniBold
                    setTextColor(palette.onSurface)
                    fitText(DesignTokens.Type.Body, lines = 2)
                })
                // Count first, so it can never be the part
                // that ellipsizes away; the host, or the
                // pasted list wording, follows. Both halves
                // are translated on their own: joined first,
                // neither matched a table entry and Persian
                // read this line in English.
                val detail = listOf(
                    L10n.t(
                        if (entry.count == 1) "1 config"
                        else "${entry.count} configs"
                    ),
                    L10n.t(entry.detail),
                ).filter { it.isNotEmpty() }.joinToString(" \u00b7 ")
                texts.addView(TextView(this).startAligned().apply {
                    text = detail
                    textSize = DesignTokens.Type.Small
                    setTextColor(palette.onSurfaceVariant)
                    fitText(DesignTokens.Type.Small)
                })
                headerRow.addView(selectedCheckSlot(selected))
                headerRow.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                // Open this subscription or pasted list: the
                // chevron expands its contained configs inside
                // the card, below the chips.
                val open = openSubscriptionId == entry.id
                val detailChevron = ImageView(this).apply {
                    setImageResource(R.drawable.ic_chevron)
                    setColorFilter(palette.onSurfaceVariant)
                    setPadding(dp(14), dp(14), dp(14), dp(14))
                    background = rounded(
                        palette.surfaceContainerHigh, DesignTokens.Radius.Full,
                    )
                    rotation = if (open) 180f else 0f
                    contentDescription = L10n.t(
                        if (open) "Hide configs" else "Show configs"
                    ) + " " + entry.name
                }
                detailChevron.setHapticClickListener {
                    if (openSubscriptionId == entry.id) {
                        openSubscriptionId = null
                        preservedCountry = preservedCountry?.copy(
                            openSubscriptionId = null,
                        )
                        openDetailView?.let { animateSubmenuBody(it, false) }
                        detailChevron.contentDescription =
                            L10n.t("Show configs") + " " + L10n.isolate(entry.name)
                        detailChevron.animate().rotation(0f)
                            .setDuration(DesignTokens.Motion.CollapseMs)
                            .setInterpolator(DesignTokens.Motion.emphasizedAccelerate())
                            .start()
                    } else {
                        openSubscriptionId = entry.id
                        openSubscriptionShown = 200
                        preservedCountry = preservedCountry?.copy(
                            openSubscriptionId = entry.id,
                            openSubscriptionShown = 200,
                        )
                        val detailView = renderBody()
                        if (detailView != null) animateSubmenuBody(detailView, true)
                        detailChevron.animate().rotation(180f)
                            .setDuration(DesignTokens.Motion.ExpandMs)
                            .setInterpolator(DesignTokens.Motion.emphasized())
                            .start()
                    }
                }
                addPressScale(detailChevron)
                headerRow.addView(
                    detailChevron,
                    LinearLayout.LayoutParams(
                        dp(DesignTokens.Component.MinTouchDp),
                        dp(DesignTokens.Component.MinTouchDp),
                    ),
                )
                entryContainer.addView(headerRow)
                // The three chips share the card's width
                // in proportion to their measured labels
                // and stretch to one height, so no chip
                // floats short and none balloons. A pasted list has
                // no link: its refresh and auto chips stay in
                // place, dimmed, and a tap says why instead
                // of pretending either can work.
                val chipsRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.FILL_VERTICAL
                    setPaddingRelative(
                        dp(DesignTokens.Space.S2), 0,
                        dp(DesignTokens.Space.S2), dp(DesignTokens.Space.S2),
                    )
                }
                val busy = entry.refreshing ||
                    entry.id in refreshingSubscriptionIds
                val refreshChip = actionChip(
                    label = L10n.t("Refresh"),
                    iconRes = R.drawable.ic_autorenew,
                    textColor = palette.onSurfaceVariant,
                    normalColor = palette.surfaceContainerHigh,
                    pressedColor = palette.primaryContainer,
                    description = if (entry.hasUrl) {
                        L10n.t("Update subscription") + " " + L10n.isolate(entry.name)
                    } else {
                        L10n.t("That subscription has no link to update")
                    },
                ) {
                    if (!entry.hasUrl) {
                        toast("That subscription has no link to update")
                        return@actionChip
                    }
                    if (!refreshingSubscriptionIds.add(entry.id)) {
                        return@actionChip
                    }
                    renderBody()
                    val appContext = applicationContext
                    thread(name = "wayout-sub-manual-refresh", isDaemon = true) {
                        val message = runCatching {
                            Subscriptions.refreshManual(appContext, entry.id)
                        }.getOrElse {
                            it.message ?: "Update failed, cache kept"
                        }
                        runOnUiThread {
                            refreshingSubscriptionIds.remove(entry.id)
                            subLabelCode = null
                            toast(message)
                            renderBody()
                            refresh()
                        }
                    }
                }
                refreshChip.alpha = if (busy || !entry.hasUrl) 0.45f else 1f
                refreshChip.isEnabled = !busy
                chipsRow.addView(
                    refreshChip,
                    LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT,
                        chipWeight(refreshChip),
                    ),
                )
                // The auto update toggle chip: the fill
                // itself is the state, filled primary while
                // the 12 hour update stands, plain while it
                // does not. No On or Off word and no check
                // sign (user order 2026-12-21); the spoken
                // description still names the state. Same
                // stored switch state and save road as the
                // row switch had.
                val autoOn = entry.hasUrl && entry.autoUpdate
                val autoChip = actionChip(
                    label = L10n.t("Auto update"),
                    iconRes = null,
                    textColor = if (autoOn) {
                        palette.onPrimary
                    } else {
                        palette.onSurfaceVariant
                    },
                    normalColor = if (autoOn) {
                        palette.primary
                    } else {
                        palette.surfaceContainerHigh
                    },
                    pressedColor = if (autoOn) {
                        palette.primaryPressed
                    } else {
                        palette.primaryContainer
                    },
                    description = if (entry.hasUrl) {
                        L10n.t("Auto update every 12 hours") + " " +
                            L10n.isolate(entry.name) +
                            L10n.t(if (autoOn) ", on" else ", off")
                    } else {
                        L10n.t("That subscription has no link to update")
                    },
                ) {
                    if (!entry.hasUrl) {
                        toast("That subscription has no link to update")
                        return@actionChip
                    }
                    if (!Subscriptions.setAutoUpdate(
                            this@MainActivity, entry.id, !entry.autoUpdate,
                        )
                    ) {
                        toast("Auto update could not be saved")
                    }
                    renderBody()
                }
                autoChip.alpha = if (entry.hasUrl) 1f else 0.45f
                chipsRow.addView(
                    autoChip,
                    LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT,
                        chipWeight(autoChip),
                    ).apply { marginStart = dp(DesignTokens.Space.S1) },
                )
                val armed = armedRemoveId == entry.id
                val removeChip = actionChip(
                    label = L10n.t(if (armed) "Remove?" else "Remove"),
                    iconRes = if (armed) null else R.drawable.ic_close,
                    textColor = if (armed) {
                        palette.error
                    } else {
                        palette.onSurfaceVariant
                    },
                    normalColor = if (armed) {
                        palette.errorContainer
                    } else {
                        palette.surfaceContainerHigh
                    },
                    pressedColor = if (armed) {
                        palette.errorContainer
                    } else {
                        palette.primaryContainer
                    },
                    description = L10n.t(
                        if (armed) "Confirm removing " + entry.name
                        else "Remove " + entry.name
                    ),
                ) { removeEntry(entry, entryCode) }
                chipsRow.addView(
                    removeChip,
                    LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT,
                        chipWeight(removeChip),
                    ).apply { marginStart = dp(DesignTokens.Space.S1) },
                )
                entryContainer.addView(chipsRow)
                if (entry.kind == Subscriptions.Kind.SUB &&
                    openSubscriptionId == entry.id
                ) {
                    val detail = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        // Inside the card now: a small inset on
                        // both sides, so config names keep the
                        // width the old row indent took.
                        setPaddingRelative(
                            dp(DesignTokens.Space.S1), 0,
                            dp(DesignTokens.Space.S1),
                            dp(DesignTokens.Space.S1),
                        )
                    }
                    openDetailView = detail
                    detail.addView(TextView(this).startAligned().apply {
                        text = L10n.t(
                            if (entry.hasUrl) {
                                "Link kept. Auto update every 12 hours when on. " +
                                    "Tap a config to use only that config."
                            } else {
                                "Pasted list. No link to update. " +
                                    "Tap a config to use only that config."
                            }
                        )
                        textSize = DesignTokens.Type.Small
                        setTextColor(palette.onSurfaceVariant)
                        setPadding(
                            dp(DesignTokens.Space.S1), dp(8),
                            dp(DesignTokens.Space.S1), dp(8),
                        )
                    })
                    val exactRaw = SavedExits.exactPick(this)
                    val wholeSelected = code == entryCode && exactRaw == null
                    val wholeRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                        setPadding(
                            dp(DesignTokens.Space.S1), dp(8),
                            dp(DesignTokens.Space.S1), dp(8),
                        )
                        val states = StateListDrawable()
                        states.addState(
                            intArrayOf(android.R.attr.state_pressed),
                            rounded(
                                palette.surfaceContainerHigh,
                                DesignTokens.Radius.Chip,
                            ),
                        )
                        states.addState(
                            intArrayOf(),
                            rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip),
                        )
                        background = states
                        contentDescription = L10n.t("Use whole subscription") +
                            " " + L10n.isolate(entry.name)
                        setHapticClickListener {
                            Engine.selectSubscription(
                                this@MainActivity, entry.id,
                            )
                            subLabelCode = null
                            session.dismiss()
                            refresh()
                        }
                    }
                    addPressScale(wholeRow)
                    wholeRow.addView(selectedCheckSlot(wholeSelected))
                    wholeRow.addView(
                        TextView(this).startAligned().apply {
                            text = L10n.t("Use whole subscription")
                            textSize = DesignTokens.Type.Body
                            typeface = rajdhaniBold
                            setTextColor(palette.primary)
                        },
                        LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                        ),
                    )
                    detail.addView(wholeRow)
                    val configs = Subscriptions.configsOf(this, entry.id)
                    if (configs.isEmpty()) {
                        detail.addView(TextView(this).startAligned().apply {
                            text = L10n.t("No configs in this subscription.")
                            textSize = DesignTokens.Type.Detail
                            setTextColor(palette.onSurfaceVariant)
                            setPadding(
                                dp(DesignTokens.Space.S1), dp(8),
                                dp(DesignTokens.Space.S1), dp(8),
                            )
                        })
                    }
                    for (config in configs.take(openSubscriptionShown)) {
                        val configRow = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                            setPadding(
                                dp(DesignTokens.Space.S1), dp(8),
                                dp(DesignTokens.Space.S1), dp(8),
                            )
                            val states = StateListDrawable()
                            states.addState(
                                intArrayOf(android.R.attr.state_pressed),
                                rounded(
                                    palette.surfaceContainerHigh,
                                    DesignTokens.Radius.Chip,
                                ),
                            )
                            states.addState(
                                intArrayOf(),
                                rounded(
                                    Color.TRANSPARENT,
                                    DesignTokens.Radius.Chip,
                                ),
                            )
                            background = states
                            contentDescription = L10n.t("Use only this config") +
                                " " + L10n.isolate(config.name)
                            setHapticClickListener {
                                Engine.pickSubscriptionExact(
                                    this@MainActivity, entry.id, config.raw,
                                )
                                subLabelCode = null
                                session.dismiss()
                                refresh()
                            }
                        }
                        addPressScale(configRow)
                        val configTexts = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                        }
                        configTexts.addView(TextView(this).startAligned().apply {
                            text = isolateFlagLabel(iranFlagSpanned(this, config.name))
                            textSize = DesignTokens.Type.Body
                            setTextColor(palette.onSurface)
                            fitText(DesignTokens.Type.Body, lines = 2)
                        })
                        configTexts.addView(TextView(this).startAligned().apply {
                            text = config.detail
                            textSize = DesignTokens.Type.Small
                            setTextColor(palette.onSurfaceVariant)
                            fitText(DesignTokens.Type.Small)
                        })
                        configRow.addView(
                            selectedCheckSlot(
                                code == entryCode && exactRaw == config.raw,
                            ),
                        )
                        configRow.addView(
                            configTexts,
                            LinearLayout.LayoutParams(
                                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                            ),
                        )
                        detail.addView(configRow)
                    }
                    if (configs.size > openSubscriptionShown) {
                        val remaining = configs.size - openSubscriptionShown
                        detail.addView(TextView(this).centerAligned().apply {
                            text = L10n.t("Show more configs") + " " +
                            L10n.isolate("($remaining)")
                            textSize = DesignTokens.Type.Body
                            typeface = rajdhaniBold
                            minHeight = dp(DesignTokens.Component.MinTouchDp)
                            setTextColor(palette.primary)
                            contentDescription = L10n.t("Show more configs")
                            setHapticClickListener {
                                openSubscriptionShown += 200
                                preservedCountry = preservedCountry?.copy(
                                    openSubscriptionShown = openSubscriptionShown,
                                )
                                renderBody()
                            }
                        })
                    }
                    entryContainer.addView(detail)
                }
                // The settings cards' gap: one S1 above each.
                body.addView(
                    entryContainer,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(DesignTokens.Space.S1) },
                )
            }
            return openDetailView
        }
        val chevron = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron)
            setColorFilter(palette.onSurfaceVariant)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Full)
            contentDescription = L10n.t("Show subscriptions")
        }
        fun toggle() {
            val opening = submenuOpen[body] != true &&
                body.visibility != View.VISIBLE || submenuOpen[body] == false
            if (opening) renderBody()
            animateSubmenuBody(body, opening)
            preservedCountry = preservedCountry?.copy(
                subscriptionsExpanded = opening,
            )
            chevron.contentDescription = L10n.t(
                if (opening) "Hide subscriptions" else "Show subscriptions"
            )
            chevron.animate().rotation(if (opening) 180f else 0f)
                        .setDuration(
                            // Proportional to the turn left,
                            // in sync with the body reveal.
                            ((if (opening) {
                                DesignTokens.Motion.ExpandMs
                            } else {
                                DesignTokens.Motion.CollapseMs
                            }) * kotlin.math.abs(
                                (if (opening) 180f else 0f) -
                                    chevron.rotation,
                            ) / 180f).toLong().coerceAtLeast(80L),
                        )
                .setInterpolator(
                    if (opening) DesignTokens.Motion.emphasized()
                    else DesignTokens.Motion.emphasizedAccelerate(),
                ).start()
        }
        val plus = FrameLayout(this).apply {
            background = rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Full)
            contentDescription = L10n.t("Add subscription or config")
            setHapticClickListener {
                showAddSubscriptionDialog {
                    // The sheet behind refreshes with the new entry
                    // in view: list open, chevron turned.
                    renderBody()
                    if (submenuOpen[body] != true &&
                        body.visibility != View.VISIBLE
                    ) {
                        toggle()
                    }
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
        texts.addView(TextView(this).startAligned().apply {
            text = L10n.t("📚 Subscriptions")
            textSize = DesignTokens.Type.Body
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        texts.addView(TextView(this).startAligned().apply {
            text = L10n.t("Your links and single configs, checked first")
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        })
        texts.setHapticClickListener { toggle() }
        header.addView(headerCheck)
        header.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(
            plus,
            LinearLayout.LayoutParams(
                dp(DesignTokens.Component.MinTouchDp),
                dp(DesignTokens.Component.MinTouchDp),
            ),
        )
        chevron.setHapticClickListener { toggle() }
        header.addView(
            chevron,
            LinearLayout.LayoutParams(
                dp(DesignTokens.Component.MinTouchDp),
                dp(DesignTokens.Component.MinTouchDp),
            ).apply {
                marginStart = dp(DesignTokens.Space.S1)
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
        if (preservedCountry?.subscriptionsExpanded == true) {
            renderBody()
            body.visibility = View.VISIBLE
            chevron.rotation = 180f
            chevron.contentDescription = L10n.t("Hide subscriptions")
        }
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
        if (addSubscriptionOpen) return
        addSubscriptionOpen = true
        registerOverlay(OverlayKind.ADD_SUBSCRIPTION)
        // Not fullscreenable and modal (user order
        // 2026-12-17): grows no taller than it opens, and
        // closes only by Add, dragging the handle down, or
        // Back. Taps inside, title included, never close it.
        val session = SheetSession(0.5f, 0.5f, modal = true)
        var cancelled = false
        session.addOnDismissStarted {
            // Dismissing is cancelling the UI side: a late fetch
            // result must not toast, reopen, or render into the
            // sheet behind after the user has left. The stored add
            // itself cannot be recalled once fetched.
            cancelled = true
            if (pendingScanTarget != null) pendingScanTarget = null
        }
        session.addOnDismissed {
            addSubscriptionOpen = false
            addSubscriptionBlank = null
            unregisterOverlay(OverlayKind.ADD_SUBSCRIPTION)
        }
        val sheet = session.sheet
        sheet.addView(TextView(this).startAligned().apply {
            text = L10n.t("Add subscription")
            textSize = DesignTokens.Type.SheetTitle
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
        })
        sheet.addView(TextView(this).startAligned().apply {
            text = L10n.t("Paste or scan a subscription link, a list of configs, or a single config.")
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setPadding(0, dp(DesignTokens.Space.S1 / 2), 0, dp(DesignTokens.Space.S2))
        })
        val blank = EditText(this).startAligned().apply {
            hint = L10n.t("Subscription link or config link")
            contentDescription = L10n.t("Subscription link or config link")
            textSize = DesignTokens.Type.Detail
            typeface = bodyFont
            setTextColor(palette.onSurface)
            setHintTextColor(palette.onSurfaceVariant)
            background = rounded(palette.surfaceContainer, DesignTokens.Radius.Chip, palette.outlineVariant)
            setPadding(dp(DesignTokens.Space.S2), dp(12), dp(DesignTokens.Space.S2), dp(12))
        }
        sheet.addView(
            blank,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                pctH(0.14f),
            ),
        )
        addSubscriptionBlank = blank
        preservedAddSubscription?.let { restored ->
            blank.setText(restored.text)
            val start = restored.selectionStart.coerceIn(0, restored.text.length)
            val end = restored.selectionEnd.coerceIn(0, restored.text.length)
            blank.setSelection(start, end)
        }
        registerOverlay(OverlayKind.ADD_SUBSCRIPTION) {
            preservedAddSubscription = PreservedAddSubscription(
                text = blank.text.toString(),
                selectionStart = blank.selectionStart,
                selectionEnd = blank.selectionEnd,
            )
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(DesignTokens.Space.S2), 0, 0)
        }
        fun dialogButton(glyph: Glyph, label: String, filled: Boolean, action: () -> Unit): View {
            val button = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                minimumWidth = 0
                // Real horizontal padding inside the pill: without
                // it the glyph sat on the pill edge and the label
                // filled the rest, so the three pills read as
                // overlapping slabs instead of centered buttons
                // (device screenshot 2026-12-28).
                setPadding(dp(DesignTokens.Space.S2), 0, dp(DesignTokens.Space.S2), 0)
                val states = StateListDrawable()
                if (filled) {
                    states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
                    states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
                } else {
                    states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Full))
                    states.addState(intArrayOf(), rounded(palette.surfaceContainer, DesignTokens.Radius.Full, palette.outlineVariant))
                }
                background = states
                contentDescription = L10n.t(label)
                setHapticClickListener { action() }
            }
            addPressScale(button)
            val tint = if (filled) palette.onPrimary else palette.onSurface
            button.addView(
                glyphView(glyph, tint),
                LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                    marginEnd = dp(DesignTokens.Space.S1)
                },
            )
            button.addView(
                TextView(this).startAligned().apply {
                    text = L10n.t(label)
                    textSize = DesignTokens.Type.Body
                    fitText(DesignTokens.Type.Body)
                    typeface = rajdhaniSemiBold
                    setTextColor(tint)
                },
                // Wrap, never weight: a weighted label inside a
                // weighted button makes the button claim room
                // beyond its third of the row. Glyph plus label
                // center as one group inside the pill.
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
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
            paste.isEnabled = false
            scan.isEnabled = false
            blank.isEnabled = false
            val appContext = applicationContext
            Thread({
                try {
                    val message = Subscriptions.add(appContext, input)
                    runOnUiThread {
                        if (!alive() || cancelled || session.isDismissed) {
                            return@runOnUiThread
                        }
                        subLabelCode = null
                        preservedAddSubscription = null
                        unregisterOverlay(OverlayKind.ADD_SUBSCRIPTION)
                        toast(message)
                        session.dismiss()
                        onAdded()
                    }
                } catch (e: IllegalArgumentException) {
                    runOnUiThread {
                        if (!alive() || cancelled || session.isDismissed) {
                            return@runOnUiThread
                        }
                        add.isEnabled = true
                        add.alpha = 1f
                        paste.isEnabled = true
                        scan.isEnabled = true
                        blank.isEnabled = true
                        toast(e.message ?: "That link could not be added.")
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        if (!alive() || cancelled || session.isDismissed) {
                            return@runOnUiThread
                        }
                        add.isEnabled = true
                        add.alpha = 1f
                        paste.isEnabled = true
                        scan.isEnabled = true
                        blank.isEnabled = true
                        toast("That link could not be added.")
                    }
                }
            }, "wayout-sub-add").start()
        }
        buttons.addView(paste, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        buttons.addView(
            scan,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(DesignTokens.Space.S1)
                marginEnd = dp(DesignTokens.Space.S1)
            },
        )
        buttons.addView(add, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        session.registerEndPaddedFooter(buttons)
        // MATCH_PARENT, like every other button row in the app
        // (announcement, update, VPN settings, speed tiles all
        // pin their row full width). Added bare, the row wrapped
        // its content, and three weighted children inside a
        // wrap-content row measured wider than the sheet inner
        // width and drew over each other (device screenshot
        // 2026-12-28: Paste, Scan and Add overlapping).
        sheet.addView(
            buttons,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        session.show()
    }

    /** The dialog and header glyphs, drawn unicolor in the close icon's stroke style. */
    private enum class Glyph { PASTE, QR, PLUS }

    private fun glyphView(glyph: Glyph, tint: Int): View = object : View(this) {
        init {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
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

    private fun countryRow(session: SheetSession, code: String?, label: CharSequence, sub: String?): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
            setPadding(dp(DesignTokens.Space.S1), dp(12), dp(DesignTokens.Space.S1), dp(12))
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.surfaceContainerHigh, DesignTokens.Radius.Chip))
            states.addState(intArrayOf(), rounded(Color.TRANSPARENT, DesignTokens.Radius.Chip))
            background = states
            // A spanned label (Iran's lion-and-sun image) is
            // not a String for L10n.t, and its object
            // replacement placeholder must never be read
            // aloud: the description carries the plain name.
            contentDescription = ((label as? String)?.let { L10n.t(it) }
                ?: label.toString().replace("\uFFFC", "").trim()) +
                if (Engine.selectedCountryCode == code) L10n.t(", selected") else ""
            setHapticClickListener {
                Engine.setCountry(this@MainActivity, code)
                session.dismiss()
                refresh()
            }
        }
        addPressScale(row)
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).startAligned().apply {
            // Flag first in the string, name after it: under
            // the RTL paragraph the flag stands at the right
            // and the name reads right-aligned beside it.
            text = (label as? String)?.let { L10n.t(it) } ?: label
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
        })
        if (sub != null) {
            texts.addView(TextView(this).startAligned().apply {
                text = L10n.t(sub)
                textSize = DesignTokens.Type.Small
                setTextColor(palette.onSurfaceVariant)
            })
        }
        row.addView(
            selectedCheckSlot(Engine.selectedCountryCode == code),
        )
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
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
        if (historySheetOpen) return
        historySheetOpen = true
        registerOverlay(OverlayKind.HISTORY) {
            preservedHistoryScrollY = historyScroll?.scrollY
            preservedHistoryPinned = historyPinned
        }
        // Opens at the default fraction; the handle drags
        // up to grow it to fullscreen, down to shrink
        // back and then close.
        val session = SheetSession(DesignTokens.Component.SheetDefaultFraction, DesignTokens.Component.SheetFullscreenFraction)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(sheetTitle("Session steps"))
        // Established entry endpoints are rectangles in
        // the same list as the steps, never a subtitle
        // under the title and never shown at connecting
        // start: Engine publishes one only when an entry
        // connection is actually made and proven, and
        // every later established entry change appends a
        // new rectangle below the previous ones in
        // chronological order, latest last and current.
        // Failed attempts publish nothing. The steps keep
        // their own nested list below, so the window and
        // auto-scroll logic counts step rows only.
        val entryList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Bottom reserve for the last row: the sheet's own bottom
            // padding plus its corner radius, so the newest entry and
            // its icon can sit fully above the sheet's bottom edge.
            // The list is inside the scroll view's child, so the
            // auto-scroll to the bottom lands on this padded end
            // and the last row ends fully in view.
            setPadding(0, 0, 0, dp(DesignTokens.Space.S1))
        }
        val listed = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(entryList)
            addView(list)
        }
        content.addView(listed)
        historySession = session
        historyList = list
        historyEntryList = entryList
        historyEntryRendered = emptyList()
        renderHistoryEntryLines()
        historyRendered = emptyList()
        // Registered before show: a failed show fires dismissal
        // bookkeeping at once, and a callback added after it
        // would never run, wedging the guard and leaving the
        // ticker updating an invisible sheet forever.
        session.addOnDismissStarted {
            if (historySession === session) {
                historySession = null
                historyList = null
                historyEntryList = null
                historyEntryRendered = emptyList()
                historyScroll = null
                historyRendered = emptyList()
                resetHistoryAutoScrollState()
            }
        }
        session.addOnDismissed {
            historySheetOpen = false
            unregisterOverlay(OverlayKind.HISTORY)
        }
        // No generic scroll restore for this sheet: the generic
        // road reopens at the previous open's position, and this
        // sheet's whole point is the newest entry. A fresh open
        // lands on the latest; a rotation restore returns to
        // where the reader was, pinned state included.
        val scroll = finishSheet(session, content)
        historyScroll = scroll
        if (session.isDismissed) return
        val restoredY = preservedHistoryScrollY
        historyPinned = preservedHistoryPinned ?: true
        resetHistoryAutoScrollState()
        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            if (historyScroll !== scroll || historyAnchorAdjusting) {
                return@setOnScrollChangeListener
            }
            val child = scroll.getChildAt(0)
            if (child == null || scroll.height == 0 || child.height == 0) {
                return@setOnScrollChangeListener
            }
            val distance = HistoryAutoScroll.maxScroll(scroll.height, child.height) -
                scroll.scrollY
            if (historyAutoScrolling) {
                // Our own glide: intermediate positions say
                // nothing about the reader, but every ending
                // clears the flag. Landing short of a bottom
                // that grew owes a fresh follow, and moving
                // against the glide is the reader taking the
                // list, so that position recomputes the pin
                // instead of leaving it frozen.
                when (
                    HistoryAutoScroll.glideEvent(
                        scrollY = scroll.scrollY,
                        targetY = historyAutoScrollTargetY,
                        lastY = historyAutoScrollLastY,
                        distancePx = distance,
                        superseded = historyAutoScrollSuperseded,
                    )
                ) {
                    HistoryAutoScroll.Glide.CONTINUE ->
                        historyAutoScrollLastY = scroll.scrollY
                    HistoryAutoScroll.Glide.LANDED ->
                        resetHistoryGlide()
                    HistoryAutoScroll.Glide.LANDED_SHORT -> {
                        resetHistoryGlide()
                        requestHistoryFollow()
                    }
                    HistoryAutoScroll.Glide.SUPERSEDED_DRAINED -> {
                        resetHistoryGlide()
                        requestHistoryFollow(instant = true)
                    }
                    HistoryAutoScroll.Glide.INTERRUPTED -> {
                        resetHistoryGlide()
                        historyPinned = HistoryAutoScroll.isNearBottom(
                            scroll.scrollY, scroll.height, child.height, dp(96),
                        )
                    }
                }
            } else {
                // The reader's own scrolling, touch or fling,
                // is the pin: near the bottom follows, up in
                // history does not, returning re-pins.
                historyPinned = HistoryAutoScroll.isNearBottom(
                    scroll.scrollY, scroll.height, child.height, dp(96),
                )
            }
        }
        scroll.setOnTouchListener { _, event ->
            if (historyScroll === scroll &&
                event.actionMasked == MotionEvent.ACTION_DOWN
            ) {
                // The finger takes the list over, including
                // from our own glide mid-flight. A follow
                // still waiting for layout becomes the
                // release's catch up instead of yanking the
                // list under the finger when layout lands.
                historyTouching = true
                resetHistoryGlide()
                if (historyFollowAfterLayout && historyPinned) {
                    historyFollowPending = true
                }
            }
            // No release handling here: the sheet drag's
            // synthetic ACTION_CANCEL reaches this listener
            // with the finger still down, and the real
            // release of a taken-over gesture never does.
            // SheetScrollView.onRealTouchEnd below is the
            // one trustworthy release, velocity included.
            false
        }
        (scroll as? SheetScrollView)?.onRealTouchEnd = { velocityY, _ ->
            if (historySession === session && historyScroll === scroll) {
                historyTouching = false
                val pending = historyFollowPending
                historyFollowPending = false
                // Only what landed under the finger is owed:
                // a nudge or a fling with nothing pending
                // keeps the reader's own ending untouched.
                if (pending) {
                    requestHistoryFollow(releaseVelocityY = velocityY)
                }
            }
        }
        // The sheet growing (drag to fullscreen, window resize,
        // rotation) changes the viewport under a pinned
        // reader: stay on the newest entry through it, judged
        // after the content is measured at the new size. A
        // width-only resize counts too, it rewraps every row
        // and moves the bottom the same way. An unpinned
        // reader keeps their place, and a finger holding the
        // list turns it into a release catch up.
        scroll.addOnLayoutChangeListener {
                _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (HistoryAutoScroll.viewportResized(
                    oldWidthPx = oldRight - oldLeft,
                    oldHeightPx = oldBottom - oldTop,
                    newWidthPx = right - left,
                    newHeightPx = bottom - top,
                ) &&
                historyScroll === scroll &&
                historySession?.isDismissed == false &&
                historyPinned
            ) {
                if (historyTouching) {
                    historyFollowPending = true
                } else {
                    requestHistoryFollow(instant = true)
                }
            }
        }
        updateOpenHistorySheet()
        if (historyPinned) {
            // Opening lands on the latest entry directly;
            // gliding there under the sheet's own opening
            // animation would read as the list running away.
            requestHistoryFollow(instant = true)
        } else if (restoredY != null) {
            // After layout, or scrollTo clamps against the
            // unmeasured content and the restored place is
            // lost on rotation.
            afterHistoryLayout(scroll, session) {
                if (!historyPinned) scroll.scrollTo(0, restoredY)
            }
        }
    }

    /** Clears the glide tracking; the pin is live again. */
    private fun resetHistoryGlide() {
        historyAutoScrolling = false
        historyAutoScrollSuperseded = false
    }

    /** Every auto-scroll flag back to a fresh sheet's state. */
    private fun resetHistoryAutoScrollState() {
        historyTouching = false
        resetHistoryGlide()
        historyFollowPending = false
        historyFollowAfterLayout = false
        historyFollowInstant = false
        historyReleaseVelocityY = null
        historyAnchorAdjusting = false
    }

    /**
     * Runs [block] once the history content is measured at
     * its current size: at once when no layout is pending,
     * otherwise on the global layout that ends the pass.
     * A post() is not this: it runs before the pass and
     * judges heights the new rows have not reached yet.
     * A stale sheet's listener removes itself and touches
     * nothing, so it cannot clear a newer sheet's state.
     */
    private fun afterHistoryLayout(
        scroll: ScrollView,
        session: SheetSession,
        block: () -> Unit,
    ) {
        val child = scroll.getChildAt(0)
        if (child == null) return
        if (scroll.isAttachedToWindow && !child.isLayoutRequested &&
            scroll.height > 0
        ) {
            block()
            return
        }
        if (!scroll.isAttachedToWindow) {
            // Detached posts run on attach, before layout:
            // re-ask then, and the layout road takes it.
            scroll.post {
                if (historyScroll === scroll &&
                    historySession === session && !session.isDismissed
                ) {
                    afterHistoryLayout(scroll, session, block)
                }
            }
            return
        }
        val observer = child.viewTreeObserver
        if (!observer.isAlive) {
            // No live observer to wait on: re-ask next frame
            // rather than dropping the follow and leaving
            // its coalescing flag raised for good.
            scroll.post {
                if (historyScroll === scroll &&
                    historySession === session && !session.isDismissed
                ) {
                    afterHistoryLayout(scroll, session, block)
                }
            }
            return
        }
        observer.addOnGlobalLayoutListener(
            object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    if (historyScroll !== scroll ||
                        historySession !== session || session.isDismissed
                    ) {
                        remove()
                        return
                    }
                    // Layout was requested again mid-pass: the
                    // heights are still moving, wait for the
                    // pass that settles them.
                    if (child.isLayoutRequested) return
                    remove()
                    block()
                }

                private fun remove() {
                    val current = child.viewTreeObserver
                    if (current.isAlive) {
                        current.removeOnGlobalLayoutListener(this)
                    }
                }
            },
        )
    }

    /**
     * Asks for a follow to the newest entry, coalesced into
     * one judgement after the pending layout pass measures
     * the new rows. Judging earlier lands one entry short,
     * and judging twice in one frame turns the glide into
     * the ScrollView's instant retarget. Coalescing never
     * erases a waiting release velocity: a plain request
     * landing on top of it (a new entry, a resize) keeps
     * the release judgement, or the follow would snap back
     * and kill a fling toward history. The pin and the
     * finger are still rechecked when the judgement runs.
     */
    private fun requestHistoryFollow(
        instant: Boolean = false,
        releaseVelocityY: Float? = null,
    ) {
        val scroll = historyScroll ?: return
        val session = historySession ?: return
        if (session.isDismissed) return
        val waiting = if (historyFollowAfterLayout) {
            HistoryAutoScroll.FollowRequest(
                historyFollowInstant, historyReleaseVelocityY,
            )
        } else {
            null
        }
        val merged = HistoryAutoScroll.coalesceFollow(
            waiting,
            HistoryAutoScroll.FollowRequest(instant, releaseVelocityY),
        )
        historyFollowInstant = merged.instant
        historyReleaseVelocityY = merged.releaseVelocityY
        if (historyFollowAfterLayout) return
        historyFollowAfterLayout = true
        afterHistoryLayout(scroll, session) {
            if (historyScroll !== scroll || historySession !== session) {
                return@afterHistoryLayout
            }
            historyFollowAfterLayout = false
            val followInstant = historyFollowInstant
            historyFollowInstant = false
            val velocityY = historyReleaseVelocityY
            historyReleaseVelocityY = null
            scrollHistoryToLatest(followInstant, velocityY)
        }
    }

    /**
     * Brings the newest Session steps entry into view when the
     * reader is pinned to it. The decision itself is
     * HistoryAutoScroll.followAction, or releaseAction when
     * [releaseVelocityY] carries a release that owed a catch
     * up: glide within one viewport, land directly beyond
     * it, nothing at all for a reader in history or a finger
     * on the list. Runs only with measured heights, through
     * requestHistoryFollow.
     */
    private fun scrollHistoryToLatest(
        instant: Boolean = false,
        releaseVelocityY: Float? = null,
    ) {
        val scroll = historyScroll ?: return
        if (historySession?.isDismissed != false) return
        val child = scroll.getChildAt(0) ?: return
        if (scroll.height == 0 || child.height == 0) return
        val max = HistoryAutoScroll.maxScroll(scroll.height, child.height)
        val animatorsEnabled =
            !instant && ValueAnimator.areAnimatorsEnabled()
        val action = if (releaseVelocityY != null) {
            HistoryAutoScroll.releaseAction(
                pinned = historyPinned,
                followPending = true,
                distancePx = max - scroll.scrollY,
                viewportPx = scroll.height,
                animatorsEnabled = animatorsEnabled,
                fingerVelocityY = releaseVelocityY,
                minFlingVelocity = ViewConfiguration.get(this)
                    .scaledMinimumFlingVelocity.toFloat(),
            )
        } else {
            HistoryAutoScroll.followAction(
                pinned = historyPinned,
                touching = historyTouching,
                distancePx = max - scroll.scrollY,
                viewportPx = scroll.height,
                animatorsEnabled = animatorsEnabled,
            )
        }
        when (action) {
            HistoryAutoScroll.Follow.NONE -> {
                // Already at the newest entry: a glide that
                // was heading here has landed, whatever its
                // target said.
                if (max - scroll.scrollY <= 1) resetHistoryGlide()
            }
            HistoryAutoScroll.Follow.JUMP -> {
                if (historyAutoScrolling &&
                    ValueAnimator.areAnimatorsEnabled()
                ) {
                    // Already gliding to the bottom: retarget
                    // the same scroller instead of jumping, or
                    // the scroller pulls the list back to its
                    // old target and the pin recomputes on the
                    // way. This covers a burst landing
                    // mid-glide and the viewport resizing
                    // under one.
                    historyAutoScrollSuperseded = false
                    historyAutoScrollTargetY = max
                    historyAutoScrollLastY = scroll.scrollY
                    (scroll as? SheetScrollView)?.abortSheetFling()
                    (scroll as? SheetScrollView)?.abortSheetFling()
                scroll.smoothScrollTo(0, max)
                } else {
                    // A jump cannot abort a ScrollView
                    // scroller, so a glide still running (its
                    // animators were turned off mid-flight)
                    // drains toward its old target after the
                    // jump: mark it superseded and the drain's
                    // end lands back on the bottom.
                    val draining = historyAutoScrolling
                    historyAutoScrolling = draining
                    historyAutoScrollSuperseded = draining
                    historyAutoScrollLastY = max
                    scroll.scrollTo(0, max)
                }
            }
            HistoryAutoScroll.Follow.SMOOTH -> {
                historyAutoScrolling = true
                historyAutoScrollSuperseded = false
                historyAutoScrollTargetY = max
                historyAutoScrollLastY = scroll.scrollY
                scroll.smoothScrollTo(0, max)
            }
        }
    }

    /**
     * While the Session steps sheet is open, keeps it live: steps the
     * narration recorded since the last render are appended, the
     * bounded history window sliding at its cap drops its oldest
     * rows and appends the new ones in place, and a full rebuild
     * happens only when the two lists do not line up at all. The
     * list stays pinned to the newest entry. Called from refresh(),
     * the same cadence that updates the pill.
     */
    /**
     * The actual entry rectangle, first in the Session
     * steps list and styled as one of its step rows: the
     * entry icon in its tinted chip, then protocol, IP
     * and port. It is never a subtitle under the title.
     * The row follows the app direction exactly like a
     * step row: icon at the logical start, right in
     * Persian and left in the other languages. The
     * Latin line itself rides one LRI isolate, so its
     * internal order never reverses while the whole
     * line stands at the logical start.
     */
    private fun buildHistoryEntryRow(text: TextView): View {
        val accent = stepAccent(StepKind.ENTRY)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pctW(0.028f), pctH(0.009f), pctW(0.028f), pctH(0.009f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(DesignTokens.Radius.Card).toFloat()
                setColor(alphaOf(palette.surfaceContainerHigh, if (darkMode) 0.55f else 0.75f))
                setStroke(dp(1), alphaOf(accent, 0.28f))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, 0, 0, pctH(0.007f)) }
            visibility = View.GONE
        }
        val chipSize = pctW(0.088f).coerceIn(dp(32), dp(44))
        val glyphSize = pctW(0.05f).coerceIn(dp(18), dp(26))
        row.addView(
            FrameLayout(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(alphaOf(accent, 0.16f))
                    setStroke(dp(1), alphaOf(accent, 0.45f))
                }
                addView(
                    ImageView(this@MainActivity).apply {
                        setImageResource(stepIcon(StepKind.ENTRY))
                        setColorFilter(accent)
                    },
                    FrameLayout.LayoutParams(glyphSize, glyphSize, Gravity.CENTER),
                )
            },
            LinearLayout.LayoutParams(chipSize, chipSize),
        )
        row.addView(
            text,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        return row
    }

    /**
     * Renders every established entry rectangle Engine
     * has published this session, chronological, latest
     * last. Nothing renders at connecting start because
     * Engine publishes only on proven standing entry.
     * Returns whether the list changed, so a pinned
     * reader can be followed after the height changes;
     * an unpinned reader is never yanked.
     */
    private fun renderHistoryEntryLines(): Boolean {
        val container = historyEntryList ?: return false
        val records = Engine.entryEndpointHistory
        if (records == historyEntryRendered) return false
        container.removeAllViews()
        for (record in records) {
            val text = TextView(this).startAligned().apply {
                // App direction and text-start alignment:
                // in Persian the rectangle reads right to
                // left like every step row, icon at the
                // logical start and the Latin protocol, IP
                // and port right-aligned as one LRI isolate
                // that never reverses internally. Other
                // languages keep the left-aligned reading.
                textSize = DesignTokens.Type.Detail
                typeface = rajdhaniSemiBold
                setTextColor(palette.onSurface)
                setLineSpacing(0f, 1.2f)
                setPaddingRelative(dp(DesignTokens.Space.S1), 0, 0, 0)
                this.text = "${BidiPolicy.LRI}${record.text}${BidiPolicy.PDI}"
            }
            val row = buildHistoryEntryRow(text)
            row.visibility = View.VISIBLE
            container.addView(row)
        }
        historyEntryRendered = records
        return true
    }

    private fun updateOpenHistorySheet() {
        val list = historyList ?: return
        val session = historySession ?: return
        if (session.isDismissed) return
        // Endpoint rectangles update on every pass, steps
        // or no steps: an established entry change can
        // land without a narration step beside it.
        val entryToggled = renderHistoryEntryLines()
        val steps = Engine.narrationHistory
        if (steps == historyRendered) {
            // The rectangle appearing or vanishing changes
            // the list height under a pinned reader; follow
            // the newest step again once it is measured.
            if (entryToggled && historyPinned && !historyTouching) {
                requestHistoryFollow()
            }
            return
        }
        val shift = HistoryAutoScroll.windowShift(historyRendered, steps)
        if (shift != null &&
            (historyRendered.isEmpty() ||
                list.childCount == historyRendered.size)
        ) {
            // The empty-state line is the list's only child when
            // nothing had happened yet; it goes before the first row.
            if (historyRendered.isEmpty()) {
                list.removeAllViews()
            } else if (shift.drop > 0) {
                // The window slid: the surviving rows move up
                // by the dropped rows' height, margins and
                // all, which is exactly the first surviving
                // row's top. Correcting the scroll by that
                // much keeps the reader's anchor row where it
                // was instead of shifting the page under them,
                // and the correction itself is not the
                // reader scrolling, so the pin does not
                // recompute on it. Mid-glide the target moves
                // into the new coordinates and the follow
                // after layout retargets the scroller.
                val anchorShiftPx =
                    list.getChildAt(shift.drop).top - list.getChildAt(0).top
                repeat(shift.drop) { list.removeViewAt(0) }
                val scroll = historyScroll
                if (anchorShiftPx > 0 && scroll != null) {
                    if (historyAutoScrolling) {
                        historyAutoScrollTargetY -= anchorShiftPx
                        historyAutoScrollLastY -= anchorShiftPx
                    } else if (scroll.scrollY > 0) {
                        historyAnchorAdjusting = true
                        try {
                            scroll.scrollTo(
                                0,
                                (scroll.scrollY - anchorShiftPx)
                                    .coerceAtLeast(0),
                            )
                        } finally {
                            historyAnchorAdjusting = false
                        }
                    }
                }
            }
            for (i in shift.appendFrom until steps.size) {
                list.addView(stepRow(steps[i], historyTimeFormat))
            }
        } else {
            list.removeAllViews()
            if (steps.isEmpty()) {
                list.addView(TextView(this).startAligned().apply {
                    text = L10n.t("Nothing yet this session.")
                    textSize = DesignTokens.Type.Body
                    setTextColor(palette.onSurfaceVariant)
                    setPadding(0, dp(DesignTokens.Space.S2), 0, 0)
                })
            } else {
                for (step in steps) list.addView(stepRow(step, historyTimeFormat))
            }
        }
        historyRendered = steps
        // Follow the newest entry only while the reader is
        // pinned to it. The pin is tracked from the reader's
        // own scrolling (see showHistorySheet), so a burst of
        // entries landing between refreshes cannot unpin a
        // reader who never moved, and a reader up in history
        // is never yanked down. Under a finger the entry
        // becomes the release's catch up instead. The follow
        // waits for the layout pass that measures the new
        // rows, and the pin is rechecked when it runs.
        if (historyTouching) {
            if (historyPinned) historyFollowPending = true
        } else {
            requestHistoryFollow()
        }
    }

    private fun stepRow(step: NarrationStep, timeFormat: SimpleDateFormat): View {
        // Polished steps (user order, 2026-12-12): every stage
        // icon sits in a tinted chip in its own relevant accent,
        // so no stage reads gray. The glyph keeps the tone color
        // for good, warn and bad, the chip wash and ring always
        // carry the stage accent, and each row is a quiet card so
        // the list has hierarchy instead of flat lines.
        val accent = stepAccent(step.kind)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pctW(0.028f), pctH(0.009f), pctW(0.028f), pctH(0.009f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(DesignTokens.Radius.Card).toFloat()
                setColor(alphaOf(palette.surfaceContainerHigh, if (darkMode) 0.55f else 0.75f))
                setStroke(dp(1), alphaOf(accent, 0.28f))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, 0, 0, pctH(0.007f)) }
        }
        val chipSize = pctW(0.088f).coerceIn(dp(32), dp(44))
        val glyphSize = pctW(0.05f).coerceIn(dp(18), dp(26))
        row.addView(
            FrameLayout(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(alphaOf(accent, 0.16f))
                    setStroke(dp(1), alphaOf(accent, 0.45f))
                }
                addView(
                    ImageView(this@MainActivity).apply {
                        setImageResource(stepIcon(step.kind))
                        setColorFilter(stepTint(step))
                    },
                    FrameLayout.LayoutParams(glyphSize, glyphSize, Gravity.CENTER),
                )
            },
            LinearLayout.LayoutParams(chipSize, chipSize),
        )
        row.addView(TextView(this).startAlignedLtr().apply {
            text = timeFormat.format(Date(step.atMs))
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
            setPaddingRelative(dp(DesignTokens.Space.S1), 0, dp(DesignTokens.Space.S1), 0)
            runCatching { fontFeatureSettings = "tnum" }
        })
        row.addView(
            TextView(this).startAligned().apply {
                text = L10n.t(step.text)
                textSize = DesignTokens.Type.Detail
                if (step.tone == StepTone.GOOD || step.tone == StepTone.BAD) {
                    typeface = rajdhaniSemiBold
                }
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

    /**
     * Each stage its accent inside the set theme's harmony (user
     * orders 2026-12-12 and 2026-12-14): the three palette hues
     * and their pairwise blends, so ten stages stay distinct
     * without leaving the theme. State stays neutral, warn keeps
     * semantic amber. Blends of contrast-tuned hues keep their
     * lightness, so chips read in light, dark and pure black.
     */
    private fun stepAccent(kind: StepKind): Int {
        fun blend(a: Int, b: Int): Int = DesignTokens.stateLayer(a, b, 0.5f)
        return when (kind) {
            StepKind.ENTRY -> palette.primary
            StepKind.LIST -> blend(palette.secondary, palette.tertiary)
            StepKind.TEST -> palette.secondary
            StepKind.POOL -> palette.tertiary
            StepKind.PROOF -> blend(palette.primary, palette.secondary)
            StepKind.CHAIN -> blend(palette.primary, palette.tertiary)
            StepKind.CLEAN -> palette.tertiary
            StepKind.NET -> blend(palette.secondary, palette.tertiary)
            StepKind.STATE -> palette.onSurfaceVariant
            StepKind.WARN -> toneOf(Cleanness.gradientColors()[1])
        }
    }

    /** Success the theme primary, warnings amber, failures the error color, progress its stage accent. */
    private fun stepTint(step: NarrationStep): Int = when (step.tone) {
        StepTone.GOOD -> palette.primary
        StepTone.WARN -> toneOf(Cleanness.gradientColors()[1])
        StepTone.BAD -> palette.error
        StepTone.NEUTRAL -> stepAccent(step.kind)
    }

    // ---------------------------------------------------------- speed test sheet
    // Explicit sizes, runs only on Start: on Iran's metered,
    // throttled roads a silent test would spend the user's data
    // and fight the live connection it claims to measure.

    /**
     * Bettbox speed test sheet (user order, 2026-12-12): traffic
     * graph tap opens it from the bottom at the shared sheet
     * fractions. Layout copied from Bettbox's Speed Test page:
     * exit node and test server card, gauge card with phase legend
     * and Start Test, download/upload/delay/jitter tiles, provider
     * attribution. Named adaptations: provider choice is three
     * chips (Apple default, Cloudflare, Speedtest) instead of
     * Bettbox's settings page; the route rule row becomes the
     * chained road, since WayOut has no clash rules; closing the
     * sheet or disconnecting cancels the test.
     */
    private fun showSpeedTestSheet() {
        if (speedSheetOpen) return
        speedSheetOpen = true
        registerOverlay(OverlayKind.SPEED)
        val session = SheetSession(
            DesignTokens.Component.SheetDefaultFraction,
            DesignTokens.Component.SheetFullscreenFraction,
        )
        session.sheet.setPadding(pctW(0.04f), 0, pctW(0.04f), 0)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(sheetTitle("Speed Test"))

        val initialSnapshot = SpeedTest.snapshot()
        var provider = initialSnapshot.provider
        var size = initialSnapshot.size
        var lastState = initialSnapshot.state
        // The run belongs to SpeedTest, not this sheet. Closing
        // or rotating detaches the listener only; reopening
        // reattaches and renders the same run or result.
        // Legend, gauge and tiles share these three exact
        // colors per phase, the theme harmony itself: download
        // primary, upload secondary, delay tertiary. Distinct
        // in every accent, never unicolor.
        val delayColor = palette.tertiary
        val downloadColor = palette.primary
        val uploadColor = palette.secondary

        // Exit node and test server card, Bettbox's top card.
        val exitCard = cleanCard()
        fun infoRow(label: String, value: CharSequence, fullRoom: Boolean = false): TextView {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, pctH(0.004f), 0, pctH(0.004f))
            }
            // Two columns (user ruling 2026-12-15): labels on
            // the start edge, values on the end edge. English
            // labels left, values right; Persian labels right,
            // values left. The value takes all free space after
            // the label, no fixed label column eating the room
            // a long config name needs.
            row.addView(TextView(this).startAligned().apply {
                text = L10n.t(label)
                textSize = DesignTokens.Type.Detail
                // Capped share plus autosize: a long label
                // in any language shrinks instead of
                // starving the value column.
                maxWidth = (windowWidthPx() * 0.38f).roundToInt()
                fitText(DesignTokens.Type.Detail)
                setTextColor(palette.onSurfaceVariant)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = pctW(0.03f) })
            val valueView = TextView(this).endAligned().apply {
                text = (value as? String)?.let { L10n.t(it) } ?: value
                textSize = DesignTokens.Type.Body
                typeface = rajdhaniSemiBold
                // Gravity.END is the value column edge in both
                // languages: right in English, left in Persian,
                // opposite the label's start edge. Paragraph
                // direction stays locale, so the Persian route
                // text itself still reads right to left inside
                // its left-aligned box.
                fitText(DesignTokens.Type.Body, lines = if (fullRoom) 2 else 1)
                setTextColor(palette.onSurface)
            }
            row.addView(valueView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            exitCard.addView(row)
            return valueView
        }
        // Exit Node is the proven exit, country and IP from
        // the trace proof through the serving chain, the same
        // identity the status card and cleanness show. The
        // config name is only a label and can claim a country
        // the exit is not in, a config named UAE exiting in
        // the Netherlands, so it stands on its own Config row
        // and never poses as the exit itself.
        // Each dynamic part is its own bidi unit, the
        // serverParts road: flag plus country one unit, IP
        // its own, config name one unit so its flag stays
        // glued before the Latin name in Persian instead
        // of jumping beside the label (2026-12-25).
        fun exitIdentity(): CharSequence = when {
            Engine.exitCountry.isNotEmpty() && Engine.exitIp.isNotEmpty() ->
                SpannableStringBuilder().apply {
                    append(
                        isolateFlagLabel(
                            countryFlagLabel(
                                DesignTokens.Type.Body *
                                    resources.displayMetrics.scaledDensity,
                                Engine.exitCountry,
                                L10n.countryName(
                                    Engine.exitCountry,
                                    Countries.nameOf(Engine.exitCountry),
                                ),
                            ),
                        ),
                    )
                    append(" · ").append(L10n.isolate(Engine.exitIp))
                }
            Engine.exitIp.isNotEmpty() -> L10n.isolate(Engine.exitIp)
            Engine.activeName.isNotEmpty() ->
                isolateFlagLabel(iranFlagSpanned(
                    DesignTokens.Type.Body *
                        resources.displayMetrics.scaledDensity,
                    Engine.activeName,
                ))
            else -> L10n.t("Current exit")
        }
        fun configIdentity(): CharSequence =
            if (Engine.activeName.isEmpty()) {
                L10n.t("Current exit")
            } else {
                isolateFlagLabel(iranFlagSpanned(
                    DesignTokens.Type.Body *
                        resources.displayMetrics.scaledDensity,
                    Engine.activeName,
                ))
            }
        fun speedExitMismatch(snapshot: SpeedTest.Snapshot): Boolean {
            val nameDiffers = snapshot.exitName.isNotEmpty() &&
                Engine.activeName.isNotEmpty() &&
                snapshot.exitName != Engine.activeName
            val ipDiffers = snapshot.exitIp.isNotEmpty() &&
                Engine.exitIp.isNotEmpty() &&
                snapshot.exitIp != Engine.exitIp
            return nameDiffers || ipDiffers
        }
        val exitView = infoRow("Exit Node", exitIdentity())
        val configView = infoRow("Config", configIdentity(), fullRoom = true)
        infoRow("Route", "Chained via Aether")
        val serverView = infoRow("Test Server", "Apple")
        content.addView(exitCard, topMarginParams())

        // Provider chips: Apple, Cloudflare, Speedtest.
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val chips = ArrayList<Pair<SpeedTest.Provider, TextView>>()
        var resetResults: () -> Unit = {}
        fun styleChips() {
            for ((chipProvider, chip) in chips) {
                val selected = chipProvider == provider
                chip.setTextColor(if (selected) palette.onPrimary else palette.onSurfaceVariant)
                chip.background = rounded(
                    if (selected) palette.primary else palette.surfaceContainerHigh,
                    DesignTokens.Radius.Full,
                )
                chip.contentDescription = L10n.t(chipProvider.label +
                    if (selected) ", selected test provider" else ", test provider")
            }
        }
        for (chipProvider in SpeedTest.Provider.entries) {
            val chip = TextView(this).centerAligned().apply {
                text = chipProvider.label
                textSize = DesignTokens.Type.Detail
                typeface = rajdhaniBold
                fitText(DesignTokens.Type.Detail)
                setPadding(pctW(0.02f), pctH(0.008f), pctW(0.02f), pctH(0.008f))
                minHeight = dp(DesignTokens.Component.MinTouchDp)
                isClickable = true
                setHapticClickListener {
                    if (!SpeedTest.running && provider != chipProvider) {
                        provider = chipProvider
                        styleChips()
                        // No stale results from the previous provider.
                        SpeedTest.select(provider, size)
                        resetResults()
                        serverView.text = L10n.isolate(chipProvider.label)
                    }
                }
            }
            chips.add(chipProvider to chip)
            // Equal shares: the row always fits the sheet,
            // labels autosize inside their share.
            chipRow.addView(chip, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { setMargins(pctW(0.01f), 0, pctW(0.01f), 0) })
        }
        styleChips()
        content.addView(chipRow, topMarginParams())

        // Size chips: Light is the founded Iran default and
        // the only size that runs without an explicit choice.
        // Bigger sizes state their exact data cost in the
        // warning under the chips before Start can run them
        // (user order, 2026-12-16).
        val sizeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val sizeChips = ArrayList<Pair<SpeedTest.Size, TextView>>()
        val sizeWarning = TextView(this).centerAligned().apply {
            textSize = DesignTokens.Type.Detail
            setLineSpacing(0f, 1.3f)
        }
        fun sizeWarningText(): String {
            val downMb = size.downloadCapBytes / (1024 * 1024)
            val upMb = size.uploadCapBytes / (1024 * 1024)
            return if (size.explicit) {
                "This size uses up to $downMb MB download and $upMb MB " +
                    "upload, ${downMb + upMb} MB in total. It runs only " +
                    "when you tap Start."
            } else {
                "Light test uses up to $downMb MB download and $upMb MB " +
                    "upload, ${downMb + upMb} MB in total."
            }
        }
        fun styleSizeChips() {
            for ((chipSize, chip) in sizeChips) {
                val selected = chipSize == size
                chip.setTextColor(if (selected) palette.onPrimary else palette.onSurfaceVariant)
                chip.background = rounded(
                    if (selected) palette.primary else palette.surfaceContainerHigh,
                    DesignTokens.Radius.Full,
                )
                val chipName = if (chipSize == SpeedTest.Size.LIGHT) {
                    "Light test"
                } else {
                    chipSize.label
                }
                chip.contentDescription = L10n.t(chipName +
                    if (selected) ", selected test size" else ", test size")
            }
            sizeWarning.text = L10n.t(sizeWarningText())
            sizeWarning.setTextColor(
                if (size.explicit) palette.error else palette.onSurfaceVariant,
            )
        }
        for (chipSize in SpeedTest.Size.entries) {
            val chip = TextView(this).centerAligned().apply {
                text = if (chipSize == SpeedTest.Size.LIGHT) {
                    L10n.t("Light test")
                } else {
                    chipSize.label
                }
                textSize = DesignTokens.Type.Detail
                typeface = rajdhaniBold
                fitText(DesignTokens.Type.Detail)
                setPadding(pctW(0.01f), pctH(0.008f), pctW(0.01f), pctH(0.008f))
                minHeight = dp(DesignTokens.Component.MinTouchDp)
                isClickable = true
                setHapticClickListener {
                    if (!SpeedTest.running && size != chipSize) {
                        size = chipSize
                        styleSizeChips()
                        SpeedTest.select(provider, size)
                        resetResults()
                    }
                }
            }
            sizeChips.add(chipSize to chip)
            sizeRow.addView(chip, LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { setMargins(pctW(0.008f), 0, pctW(0.008f), 0) })
        }
        styleSizeChips()
        content.addView(sizeRow, topMarginParams())
        content.addView(sizeWarning, topMarginParams())

        // Gauge card: gauge, phase legend, Start Test.
        val gaugeCard = cleanCard()
        val gauge = SpeedGaugeView(delayColor, downloadColor, uploadColor).apply {
            contentDescription = L10n.t("Speed gauge. Ready.")
        }
        gaugeCard.addView(
            gauge,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                pctH(0.30f).coerceIn(dp(190), dp(320)),
            ),
        )
        // Legend dots carry the exact colors the gauge arc uses
        // per phase, so the legend can never disagree with it.
        val legend = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        for ((label, color) in listOf(
            "Delay" to delayColor,
            "Download" to downloadColor,
            "Upload" to uploadColor,
        )) {
            // Dot and label are one centered pair per third:
            // weighted label cells separated the pairs and
            // left the first dot flush at the card edge in
            // Persian (2026-12-25).
            val pair = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            pair.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                marginEnd = dp(DesignTokens.Space.S1 / 2)
            })
            pair.addView(
                TextView(this).startAligned().apply {
                    text = L10n.t(label)
                    textSize = DesignTokens.Type.Detail
                    fitText(DesignTokens.Type.Detail)
                    setTextColor(palette.onSurfaceVariant)
                },
            )
            legend.addView(
                pair,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        gaugeCard.addView(legend)
        val startButton = Button(this).centerAligned().apply {
            text = L10n.t("▶  Start Test")
            textSize = DesignTokens.Type.Body
            fitText(DesignTokens.Type.Body)
            typeface = rajdhaniBold
            isAllCaps = false
            setTextColor(palette.onPrimary)
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
            states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onPrimary)),
                states,
                rounded(palette.onPrimary, DesignTokens.Radius.Full),
            )
        }
        gaugeCard.addView(startButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            pctH(0.062f).coerceIn(dp(DesignTokens.Component.MinTouchDp), dp(64)),
        ).apply { setMargins(pctW(0.06f), pctH(0.014f), pctW(0.06f), 0) })
        content.addView(gaugeCard, topMarginParams())

        // Result tiles, Bettbox's two by two. Label and value
        // carry the phase color, the same color the legend
        // dot and gauge arc use for that phase.
        fun tile(label: String, color: Int): TextView {
            val tileCard = cleanCard()
            tileCard.addView(
                TextView(this).startAligned().apply {
                    text = L10n.t(label)
                    textSize = DesignTokens.Type.Detail
                    fitText(DesignTokens.Type.Detail)
                    typeface = rajdhaniBold
                    setTextColor(color)
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            val value = TextView(this).startAligned().apply {
                text = "-"
                textSize = DesignTokens.Type.Status
                fitText(DesignTokens.Type.Status)
                typeface = rajdhaniBold
                setTextColor(color)
                runCatching { fontFeatureSettings = "tnum" }
            }
            tileCard.addView(
                value,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            return value
        }
        val tileRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val downloadTile = tile("↓ Download", downloadColor)
        val uploadTile = tile("↑ Upload", uploadColor)
        tileRow1.addView(downloadTile.parent as View, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = pctW(0.015f)
        })
        tileRow1.addView(uploadTile.parent as View, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = pctW(0.015f)
        })
        content.addView(tileRow1, topMarginParams())
        val tileRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val delayTile = tile("Delay", delayColor)
        val jitterTile = tile("Jitter", delayColor)
        tileRow2.addView(delayTile.parent as View, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = pctW(0.015f)
        })
        tileRow2.addView(jitterTile.parent as View, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = pctW(0.015f)
        })
        content.addView(tileRow2, topMarginParams())

        val noteView = TextView(this).startAligned().apply {
            text = L10n.t("Speed test servers are provided by public third parties. " +
                "Special thanks to Apple, Cloudflare and Speedtest by Ookla.")
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
            setLineSpacing(0f, 1.3f)
        }
        content.addView(noteView, topMarginParams())

        fun formatSpeed(bps: Double): String {
            if (bps <= 0) return "-"
            val mbps = bps / 1e6
            return if (mbps >= 1000) {
                String.format(Locale.US, "%.2f Gbps", mbps / 1000)
            } else {
                String.format(Locale.US, "%.1f Mbps", mbps)
            }
        }

        resetResults = {
            downloadTile.text = "-"
            uploadTile.text = "-"
            delayTile.text = "-"
            jitterTile.text = "-"
            lastState = SpeedTest.State()
            gauge.setState(lastState)
            gauge.contentDescription = L10n.t("Speed gauge. Ready.")
            startButton.text = L10n.t("▶  Start Test")
            startButton.contentDescription = L10n.t("Start speed test")
        }
        var firstRender = true
        fun render(state: SpeedTest.State) {
            lastState = state
            // The exit can switch under an open sheet; the card
            // follows the serving identity, never a stale snapshot.
            exitView.text = exitIdentity()
            configView.text = configIdentity()
            val serverParts = ArrayList<CharSequence>()
            if (state.serverCountry.length == 2) {
                serverParts.add(
                    countryFlagLabel(
                        serverView, state.serverCountry, state.serverCountry,
                    ),
                )
            }
            if (state.serverCity.isNotEmpty()) serverParts.add(state.serverCity)
            if (state.serverColo.isNotEmpty()) serverParts.add(state.serverColo)
            if (state.serverSponsor.isNotEmpty()) serverParts.add(state.serverSponsor)
            serverParts.add(provider.label)
            // Each dynamic part is its own bidi unit: the
            // separator dots cannot jump between a Persian
            // city or sponsor and the Latin provider name.
            serverView.text = SpannableStringBuilder().apply {
                serverParts.forEachIndexed { index, part ->
                    if (index > 0) append(" · ")
                    append(isolateFlagLabel(part))
                }
            }
            gauge.setState(state)
            // Tiles carry the live phase speed while it runs,
            // Bettbox's tile shape, then the final value. A
            // tile that stands empty through its phase and
            // jumps at the end reads as broken on device.
            downloadTile.text = L10n.isolate(formatSpeed(
                if (state.phase == SpeedTest.Phase.DOWNLOAD) state.speedBps
                else state.downloadBps,
            ))
            uploadTile.text = L10n.isolate(formatSpeed(
                if (state.phase == SpeedTest.Phase.UPLOAD) state.speedBps
                else state.uploadBps,
            ))
            if (state.latencyMs > 0) {
                delayTile.text = L10n.isolate(
                    L10n.counter(state.latencyMs.roundToInt().toString()) +
                        " ms",
                )
                jitterTile.text = L10n.isolate(
                    L10n.counter(state.jitterMs.roundToInt().toString()) +
                        " ms",
                )
            } else {
                delayTile.text = "-"
                jitterTile.text = "-"
            }
            gauge.contentDescription = L10n.t("Speed gauge. " + when (state.phase) {
                SpeedTest.Phase.CONNECTING -> "Ready."
                SpeedTest.Phase.LATENCY -> "Measuring delay."
                SpeedTest.Phase.DOWNLOAD -> "Download ${formatSpeed(state.speedBps)}."
                SpeedTest.Phase.UPLOAD -> "Upload ${formatSpeed(state.speedBps)}."
                SpeedTest.Phase.DONE ->
                    "Done. Download ${formatSpeed(state.downloadBps)}, " +
                        "upload ${formatSpeed(state.uploadBps)}."
                SpeedTest.Phase.FAILED -> "Failed."
            })
            startButton.text = L10n.t(when {
                SpeedTest.running -> "■  Stop"
                state.phase == SpeedTest.Phase.DONE || state.phase == SpeedTest.Phase.FAILED -> "▶  Test Again"
                else -> "▶  Start Test"
            })
            startButton.contentDescription = L10n.t(when {
                SpeedTest.running -> "Stop speed test"
                state.phase == SpeedTest.Phase.DONE ||
                    state.phase == SpeedTest.Phase.FAILED -> "Run speed test again"
                else -> "Start speed test"
            })
            if (state.error.isNotEmpty()) noteView.text = L10n.t(state.error)
        }

        startButton.setHapticClickListener {
            if (SpeedTest.running) {
                SpeedTest.cancel()
                render(SpeedTest.snapshot().state)
                noteView.text = L10n.t("Speed test servers are provided by public third parties. " +
                    "Special thanks to Apple, Cloudflare and Speedtest by Ookla.")
            } else if (Engine.phase != Engine.Phase.CONNECTED) {
                noteView.text = L10n.t("Connect first. The test runs through the chained exit.")
            } else {
                downloadTile.text = "-"
                uploadTile.text = "-"
                delayTile.text = "-"
                jitterTile.text = "-"
                noteView.text = L10n.t("Speed test servers are provided by public third parties. " +
                    "Special thanks to Apple, Cloudflare and Speedtest by Ookla.")
                if (Engine.gamingBackgroundPaused()) {
                    android.widget.Toast.makeText(
                        this@MainActivity,
                        L10n.t("Speed test waits until gaming ends"),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    render(SpeedTest.start(provider, size, Engine.activeName, Engine.exitIp).state)
                }
            }
        }

        // Disconnect or an outside cancel pushes no state (the
        // cancelled generation is suppressed), so the sheet
        // syncs from refresh: a dead run returns the button and
        // gauge to Ready instead of standing on Stop forever.
        val speedListener: (SpeedTest.Snapshot) -> Unit = { snapshot ->
            runOnUiThread {
                if (alive() && !session.isDismissed && content.isAttachedToWindow) {
                    if (speedExitMismatch(snapshot) &&
                        (snapshot.running || snapshot.state != SpeedTest.State())
                    ) {
                        if (snapshot.running) SpeedTest.cancel() else SpeedTest.reset()
                        render(SpeedTest.snapshot().state)
                        return@runOnUiThread
                    }
                    if (provider != snapshot.provider || size != snapshot.size) {
                        provider = snapshot.provider
                        size = snapshot.size
                        styleChips()
                        styleSizeChips()
                    }
                    render(snapshot.state)
                }
            }
        }
        speedSheetSync = {
            when {
                session.isDismissed -> speedSheetSync = null
                Engine.phase != Engine.Phase.CONNECTED &&
                    (SpeedTest.running || lastState != SpeedTest.State()) -> {
                    if (SpeedTest.running) SpeedTest.cancel() else SpeedTest.reset()
                    render(SpeedTest.snapshot().state)
                    noteView.text = L10n.t(
                        "Connect first. The test runs through the chained exit.",
                    )
                }
                speedExitMismatch(SpeedTest.snapshot()) &&
                    (SpeedTest.running || lastState != SpeedTest.State()) -> {
                    if (SpeedTest.running) SpeedTest.cancel() else SpeedTest.reset()
                    render(SpeedTest.snapshot().state)
                }
                exitView.text?.toString() != exitIdentity() ||
                    configView.text?.toString() != configIdentity() -> {
                    exitView.text = exitIdentity()
                    configView.text = configIdentity()
                }
            }
        }
        session.addOnDismissStarted {
            speedSheetSync = null
            SpeedTest.detach(speedListener)
        }
        // Attach after every view exists, then paint the preserved
        // snapshot at once: a reopened sheet never flashes Ready
        // over a running or finished test.
        val attached = SpeedTest.attach(speedListener)
        provider = attached.provider
        size = attached.size
        styleChips()
        styleSizeChips()
        if ((Engine.phase != Engine.Phase.CONNECTED ||
                speedExitMismatch(attached)) &&
            (attached.running || attached.state != SpeedTest.State())
        ) {
            if (attached.running) SpeedTest.cancel() else SpeedTest.reset()
            render(SpeedTest.snapshot().state)
            if (Engine.phase != Engine.Phase.CONNECTED) {
                noteView.text = L10n.t(
                    "Connect first. The test runs through the chained exit.",
                )
            }
        } else {
            render(attached.state)
        }
        session.addOnDismissed {
            speedSheetOpen = false
            unregisterOverlay(OverlayKind.SPEED)
        }
        // Two tabs (user order 2026-12-23): Speed Test first,
        // Connections second, Bettbox's screen adapted in
        // engine/Connections.kt. Existing speed views move
        // whole into page one, untouched.
        val speedPage = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        while (content.childCount > 1) {
            val child = content.getChildAt(1)
            content.removeViewAt(1)
            speedPage.addView(child)
        }
        val connectionsPage = buildConnectionsPage(session)
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val tabViews = ArrayList<TextView>()
        fun styleTabs(selected: Int) {
            tabViews.forEachIndexed { index, tab ->
                val on = index == selected
                tab.isSelected = on
                tab.contentDescription = tab.text?.toString() +
                    if (on) L10n.t(", selected") else ""
                tab.setTextColor(if (on) palette.onPrimary else palette.onSurfaceVariant)
                tab.background = rounded(
                    if (on) palette.primary else palette.surfaceContainerHigh,
                    DesignTokens.Radius.Full,
                )
            }
        }
        // Tab chips only (user order 2026-12-25): the swipe
        // gesture is gone, tapping a chip slides between
        // pages with the standard transition; arriving on
        // Connections renders it at once instead of waiting
        // for its one-second tick.
        val pager = TabPagerLayout(
            listOf(speedPage, connectionsPage),
        ) { selected ->
            preservedConnectionsTab = selected
            styleTabs(selected)
            if (selected == 1) {
                (connectionsPage.tag as? () -> Unit)?.invoke()
            }
        }
        for ((index, label) in listOf("Speed Test", "Connections").withIndex()) {
            val tab = TextView(this).centerAligned().apply {
                text = L10n.t(label)
                textSize = DesignTokens.Type.Detail
                typeface = rajdhaniBold
                fitText(DesignTokens.Type.Detail)
                setPadding(pctW(0.02f), pctH(0.008f), pctW(0.02f), pctH(0.008f))
                minHeight = dp(DesignTokens.Component.MinTouchDp)
                isClickable = true
                setHapticClickListener { pager.setPage(index, animate = true) }
            }
            tabViews.add(tab)
            tab.isSelected = index == 0
            tabRow.addView(tab, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { setMargins(pctW(0.01f), 0, pctW(0.01f), 0) })
        }
        styleTabs(preservedConnectionsTab.coerceIn(0, 1))
        if (preservedConnectionsTab == 1) {
            pager.setPage(1, animate = false)
        }
        content.addView(tabRow, topMarginParams())
        content.addView(pager)
        finishSheet(session, content, OverlayKind.SPEED)
        staggerIn(content)
    }

    /**
     * Bettbox Connections page (user order 2026-12-23), second
     * tab of the speed sheet. Bettbox polls its core every
     * second only while the page shows; same cadence here,
     * handler stops on dismiss and while the tab is hidden.
     * Data road and its honest limits: engine/Connections.kt.
     */
    private fun buildConnectionsPage(session: SheetSession): LinearLayout {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var filter = preservedConnectionsFilter // 0 active, 1 closed
        // TCP and UDP chips (user order 2026-12-25): both on
        // by default, either can turn off, the last enabled
        // one cannot, so the list never traps empty.
        var tcpOn = preservedConnectionsTcp
        var udpOn = preservedConnectionsUdp
        var renderNow: () -> Unit = {}
        // A card expand/collapse animation in flight: the
        // one-second re-render waits it out instead of
        // rebuilding the list mid-animation.
        var animatingUntilMs = 0L
        // App groups expanded by UID; first group opens by
        // default so destinations are visible without a tap.
        val expandedApps = HashSet(preservedConnectionsExpanded)
        var expansionSeeded = preservedConnectionsSeeded ||
            preservedConnectionsExpanded.isNotEmpty()
        var groupLimit = 30
        var rowLimit = 30
        // Icon and label cache by package: the page re-renders
        // every second and PackageManager is not free.
        val appIdentityCache = HashMap<String, Pair<android.graphics.drawable.Drawable?, String>>()
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val filterViews = ArrayList<TextView>()
        fun chip(label: String, onTap: () -> Unit): TextView = TextView(this).centerAligned().apply {
            text = L10n.t(label)
            textSize = DesignTokens.Type.Detail
            typeface = rajdhaniBold
            fitText(DesignTokens.Type.Detail)
            setPadding(pctW(0.015f), pctH(0.007f), pctW(0.015f), pctH(0.007f))
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            isClickable = true
            setHapticClickListener {
                onTap()
                renderNow()
            }
        }
        fun styleFilters(activeCount: Int, closedCount: Int) {
            val labels = listOf(
                "${L10n.t("Active")} ${L10n.count(activeCount)}",
                "${L10n.t("Closed")} ${L10n.count(closedCount)}",
                "TCP",
                "UDP",
            )
            filterViews.forEachIndexed { index, view ->
                view.text = L10n.isolateRtl(labels[index])
                val on = when (index) {
                    0, 1 -> filter == index
                    2 -> tcpOn
                    else -> udpOn
                }
                view.setTextColor(if (on) palette.onPrimary else palette.onSurfaceVariant)
                view.isSelected = on
                view.contentDescription = labels[index] +
                    if (on) L10n.t(", selected") else ""
                view.background = rounded(
                    if (on) palette.primary else palette.surfaceContainerHigh,
                    DesignTokens.Radius.Full,
                )
            }
        }
        for (index in 0..1) {
            val view = chip("") { filter = index }
            filterViews.add(view)
            filterRow.addView(view, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { setMargins(pctW(0.008f), 0, pctW(0.008f), 0) })
        }
        val tcpView = chip("TCP") {
            // Last enabled protocol stays on.
            if (!tcpOn || udpOn) tcpOn = !tcpOn
        }
        filterViews.add(tcpView)
        filterRow.addView(tcpView, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
        ).apply { setMargins(pctW(0.02f), 0, pctW(0.008f), 0) })
        val udpView = chip("UDP") {
            if (!udpOn || tcpOn) udpOn = !udpOn
        }
        filterViews.add(udpView)
        filterRow.addView(udpView, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
        ).apply { setMargins(pctW(0.008f), 0, pctW(0.008f), 0) })
        page.addView(filterRow, topMarginParams())
        val note = TextView(this).centerAligned().apply {
            text = L10n.t("Totals count traffic since connect. Connections stay in memory only.")
            textSize = DesignTokens.Type.Detail
            setTextColor(palette.onSurfaceVariant)
        }
        page.addView(note, topMarginParams())
        page.addView(listBox)

        fun relativeTime(ms: Long): String {
            val seconds = ((System.currentTimeMillis() - ms) / 1000).coerceAtLeast(0)
            return L10n.ago(seconds)
        }
        fun rateText(entry: Connections.Entry): String {
            val up = formatRate(entry.upRate)
            val down = formatRate(entry.downRate)
            return "${up.first} ${up.second} ↑  ${down.first} ${down.second} ↓"
        }
        fun bytesText(bytes: Long): String = formatBytes(bytes)
        // Incremental render (device freeze 2026-12-25):
        // volatile totals and rates must never rebuild the
        // list. The old signature folded every total and
        // rate in, so each one-second tick removed and
        // re-inflated up to thirty cards plus expanded rows
        // on the main thread, destroying the header under
        // the user's finger and freezing touch for a
        // second. Now the signature is structure only
        // (which groups and rows exist, filter, expanded);
        // a tick with the same structure updates text in
        // place through registered updaters, setting text
        // only when it changed. Full rebuild happens only
        // when structure truly changes.
        var lastStructure: String? = null
        var lastBaseStructure: String? = null
        var tapExpandedSync = false
        val valueUpdaters =
            ArrayList<(Connections.Snapshot) -> Unit>()
        // Lookup maps built once per tick, so updaters are
        // O(1) each instead of rescanning every row.
        var latestGroupByUid: Map<Int, Connections.AppGroup> =
            emptyMap()
        var latestEntryById: Map<String, Connections.Entry> =
            emptyMap()
        fun setTextIfChanged(view: TextView, value: String) {
            if (view.text?.toString() != value) view.text = value
        }
        fun render() {
            val snapshot = Connections.snapshotAll()
            val active = snapshot.active
            val closed = snapshot.closed
            fun protoCount(rows: List<Connections.Entry>): Int = rows.count {
                (tcpOn && it.network == "tcp") || (udpOn && it.network == "udp")
            }
            // Chip style and the preserved choice land at
            // once, even mid card animation: a chip tapped
            // during an expand read stale until the next tick
            // and lost its choice if the sheet closed first.
            // Only the list rebuild waits the animation out.
            styleFilters(protoCount(active), protoCount(closed))
            preservedConnectionsFilter = filter
            preservedConnectionsTcp = tcpOn
            preservedConnectionsUdp = udpOn
            if (System.currentTimeMillis() < animatingUntilMs) return
            val shown = (if (filter == 0) active else closed)
                .filter {
                    (tcpOn && it.network == "tcp") ||
                        (udpOn && it.network == "udp")
                }
            // Stable order signature: rows and groups sort
            // by identity, never by rank. Totals move every
            // second and rank swaps between two standing
            // groups are not a structure change; folding the
            // ranked order in rebuilt the whole list on a
            // swap. The standing order holds until membership
            // truly changes, values update in place.
            // Order-independent membership hash, no sort
            // and no giant concatenated string per tick:
            // each entry and group folds its fields with
            // separators into one hash, and sum plus xor
            // over the set stands the same under any rank
            // order while a membership change moves it.
            var entrySum = 0L
            var entryXor = 0L
            for (e in shown) {
                val h = listOf<Any?>(
                    e.id, e.uid, e.network, e.displayHost,
                    e.remotePort, e.closed,
                ).hashCode().toLong()
                entrySum += h
                entryXor = entryXor xor (h * 31L)
            }
            var groupSum = 0L
            var groupXor = 0L
            for (g in snapshot.groups) {
                val h = listOf<Any?>(g.uid, g.packageName)
                    .hashCode().toLong()
                groupSum += h
                groupXor = groupXor xor (h * 31L)
            }
            val baseStructure = listOf<Any?>(
                filter, tcpOn, udpOn, Engine.exitCountry,
                Engine.activeName, shown.size, entrySum, entryXor,
                snapshot.groups.size, groupSum, groupXor,
            ).joinToString("|")
            // Seed before the structure signature: seeding
            // during the rebuild changed the expanded set
            // after the signature stood, so the next tick
            // rebuilt the whole list again. The first
            // group that actually shows rows opens, never
            // a filtered-out group nobody can see.
            if (!expansionSeeded) {
                val firstShown = snapshot.groups.firstOrNull { group ->
                    shown.any { it.uid == group.uid }
                }
                if (firstShown != null) {
                    expansionSeeded = true
                    preservedConnectionsSeeded = true
                    expandedApps.add(firstShown.uid)
                }
            }
            val structure = baseStructure + "|" +
                expandedApps.sorted().joinToString(",") +
                "|" + groupLimit + "|" + rowLimit
            preservedConnectionsExpanded.clear()
            preservedConnectionsExpanded.addAll(expandedApps)
            // Same structure, or only the expanded set
            // changed by a tap whose rows already built
            // lazily in place: update values, never rebuild.
            if (listBox.childCount > 0 &&
                (structure == lastStructure ||
                    (tapExpandedSync &&
                        baseStructure == lastBaseStructure))
            ) {
                lastStructure = structure
                lastBaseStructure = baseStructure
                tapExpandedSync = false
                latestGroupByUid =
                    snapshot.groups.associateBy { it.uid }
                latestEntryById =
                    (snapshot.active + snapshot.closed)
                        .associateBy { it.id }
                for (update in valueUpdaters) update(snapshot)
                return
            }
            tapExpandedSync = false
            lastStructure = structure
            lastBaseStructure = baseStructure
            valueUpdaters.clear()
            listBox.removeAllViews()
            if (shown.isEmpty()) {
                listBox.addView(TextView(this).centerAligned().apply {
                    text = L10n.t(
                        if (snapshot.groups.isEmpty()) "No connections"
                        else "No connections match this filter",
                    )
                    textSize = DesignTokens.Type.Body
                    setTextColor(palette.onSurfaceVariant)
                    setPadding(0, pctH(0.03f), 0, pctH(0.03f))
                })
                return
            }
            val exitChip = SpannableStringBuilder().apply {
                if (Engine.exitCountry.isNotEmpty()) {
                    append(
                        countryFlagLabel(
                            DesignTokens.Type.Detail *
                                resources.displayMetrics.scaledDensity,
                            Engine.exitCountry,
                            Countries.nameOf(Engine.exitCountry),
                        ),
                    )
                }
                if (Engine.activeName.isNotEmpty()) {
                    if (isNotEmpty()) append(" \u00b7 ")
                    append(
                        iranFlagSpanned(
                            DesignTokens.Type.Detail *
                                resources.displayMetrics.scaledDensity,
                            Engine.activeName,
                        ),
                    )
                }
            }
            val shownByUid = shown.groupBy { it.uid }
            var renderedRows = 0
            var renderedGroups = 0
            var skippedGroups = 0
            for (group in snapshot.groups) {
                val rows = shownByUid[group.uid].orEmpty()
                // Filters narrow destination rows; a group with
                // no row under the filter hides, totals stay
                // session totals on the groups that show.
                if (rows.isEmpty()) continue
                if (renderedRows >= 60 || renderedGroups >= groupLimit) {
                    skippedGroups++
                    continue
                }
                renderedGroups++
                val expanded = group.uid in expandedApps
                // The app-wide cleanCard radial glow wash from
                // the top corner, theme primary, on the open
                // card only: eye-candy in the app design
                // language, no animation, no per-frame cost,
                // and closed cards stay calm in a long list.
                val card = cleanCard(
                    glowColor = if (expanded) palette.primary else null,
                )
                // Header layout (user order 2026-12-25): totals
                // never hide behind ellipsis. Row one icon, app
                // name, active count, chevron. Row two package
                // small, middle truncation only. Row three two
                // equal columns, Sent total with rate and
                // Received total with rate, each column its own
                // lines so narrow width and large font wrap by
                // column, never clip. RTL mirrors by layout.
                val header = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    isClickable = true
                    minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                }
                // The language rides the cache key: a label
                // read in Persian can never serve English,
                // even if this page somehow outlives the
                // recreation a language switch performs.
                val identityKey = L10n.language + "\u0000" + group.packageName
                val identity = appIdentityCache.getOrPut(identityKey) {
                    val drawable = runCatching {
                        if (group.packageName.isNotEmpty()) {
                            packageManager.getApplicationIcon(group.packageName)
                        } else {
                            packageManager.defaultActivityIcon
                        }
                    }.getOrNull()
                    val label = runCatching {
                        if (group.packageName.isNotEmpty()) {
                            localizedAppLabel(
                                packageManager.getApplicationInfo(group.packageName, 0),
                            )
                        } else {
                            L10n.t("Unknown app")
                        }
                    }.getOrDefault(group.packageName.ifEmpty { L10n.t("Unknown app") })
                    drawable to label
                }
                val titleRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val icon = ImageView(this).apply {
                    // Mutate: the cached drawable is shared
                    // across renders and must not carry state.
                    identity.first?.let { setImageDrawable(it.mutate()) }
                    importantForAccessibility =
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                titleRow.addView(icon, LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                    marginEnd = pctW(0.03f)
                })
                titleRow.addView(TextView(this).startAligned(Gravity.CENTER_VERTICAL).apply {
                    // App names wear their own language: no
                    // LTR isolate around a Persian or mixed
                    // name, logical start alignment only.
                    text = identity.second
                    textSize = DesignTokens.Type.Body
                    typeface = rajdhaniSemiBold
                    fitText(DesignTokens.Type.Body, lines = 2)
                    setTextColor(palette.onSurface)
                }, LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                ))
                val activeCountView = TextView(this).endAligned(Gravity.CENTER_VERTICAL).apply {
                    text = L10n.isolateRtl(
                        "${L10n.t("Active")} ${L10n.count(group.activeCount)}",
                    )
                    textSize = DesignTokens.Type.Detail
                    maxWidth = (windowWidthPx() * 0.30f).roundToInt()
                    fitText(DesignTokens.Type.Detail, lines = 2)
                    setTextColor(palette.onSurfaceVariant)
                }
                titleRow.addView(activeCountView)
                valueUpdaters.add { _ ->
                    latestGroupByUid[group.uid]
                        ?.let { latest ->
                            // Updaters write the same isolates
                            // the first paint stood: a raw
                            // rewrite stripped them on the
                            // first tick and the Persian row
                            // reordered under the user.
                            setTextIfChanged(
                                activeCountView,
                                L10n.isolateRtl(
                                    "${L10n.t("Active")} " +
                                        L10n.count(latest.activeCount),
                                ),
                            )
                        }
                }
                // Real vector chevron in a fixed square box,
                // same road as settings sections: the text
                // glyph with start padding rotated around a
                // pivot offset from the glyph, so it orbited
                // and stuck to the Active text instead of
                // turning in place (device video 2026-12-25).
                // Fixed end column, symmetric padding, glyph
                // centered, rotation only.
                val chevron = ImageView(this).apply {
                    setImageResource(R.drawable.ic_chevron)
                    setColorFilter(palette.onSurfaceVariant)
                    scaleType = ImageView.ScaleType.CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    importantForAccessibility =
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    rotation = if (expanded) 180f else 0f
                }
                titleRow.addView(
                    chevron,
                    LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                        marginStart = pctW(0.02f)
                    },
                )
                header.addView(titleRow)
                if (group.packageName.isNotEmpty()) {
                    header.addView(
                        TextView(this).startAlignedLtr().apply {
                            text = group.packageName
                            textSize = DesignTokens.Type.Detail
                            // Dynamic data: shrink first,
                            // middle truncation only below
                            // the floor.
                            ellipsize = TextUtils.TruncateAt.MIDDLE
                            fitText(DesignTokens.Type.Detail, lines = 2)
                            setTextColor(palette.onSurfaceVariant)
                            setPaddingRelative(dp(42) + pctW(0.03f), 0, 0, 0)
                        },
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                }
                val rate = formatRate(group.upRate)
                val downRate = formatRate(group.downRate)
                fun totalColumn(
                    labelText: String,
                    total: Long,
                    ratePair: Pair<String, String>,
                    arrow: String,
                    sent: Boolean,
                ): LinearLayout {
                    val totalView = TextView(this).startAligned().apply {
                        text = L10n.isolateRtl("$labelText ${bytesText(total)} $arrow")
                        textSize = DesignTokens.Type.Detail
                        fitText(DesignTokens.Type.Detail, lines = 2)
                        typeface = rajdhaniSemiBold
                        setTextColor(palette.onSurface)
                    }
                    val rateView = TextView(this).startAligned().apply {
                        // Same RTL isolate and start anchor as
                        // the total above: an LTR isolate put
                        // the rate block on the opposite edge
                        // of its column in Persian.
                        text = L10n.isolateRtl("${ratePair.first} ${ratePair.second} $arrow")
                        textSize = DesignTokens.Type.Detail
                        fitText(DesignTokens.Type.Detail, lines = 2)
                        setTextColor(palette.onSurfaceVariant)
                    }
                    valueUpdaters.add { _ ->
                        latestGroupByUid[group.uid]
                            ?.let { latest ->
                                val latestTotal = if (sent) {
                                    latest.sentBytes
                                } else {
                                    latest.receivedBytes
                                }
                                val latestRate = formatRate(
                                    if (sent) latest.upRate
                                    else latest.downRate,
                                )
                                setTextIfChanged(
                                    totalView,
                                    L10n.isolateRtl(
                                        "$labelText " +
                                            "${bytesText(latestTotal)} $arrow",
                                    ),
                                )
                                setTextIfChanged(
                                    rateView,
                                    L10n.isolateRtl(
                                        "${latestRate.first} " +
                                            "${latestRate.second} $arrow",
                                    ),
                                )
                            }
                    }
                    return LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(
                            totalView,
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ),
                        )
                        addView(
                            rateView,
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ),
                        )
                    }
                }
                val totalsRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPaddingRelative(dp(42) + pctW(0.03f), pctH(0.006f), 0, 0)
                }
                totalsRow.addView(
                    totalColumn(
                        L10n.t("Sent"), group.sentBytes, rate, "\u2191", true,
                    ),
                    LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                    ),
                )
                totalsRow.addView(
                    totalColumn(
                        L10n.t("Received"), group.receivedBytes,
                        downRate, "\u2193", false,
                    ),
                    LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                    ),
                )
                header.addView(totalsRow)
                card.addView(header)
                // Destination rows live in a body the shared
                // submenu road animates, same gentle standard
                // speed as settings sections (user order
                // 2026-12-25). Rows build lazily on first open;
                // an already-expanded group builds at render.
                val body = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = if (expanded) View.VISIBLE else View.GONE
                }
                card.addView(
                    body,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ),
                )
                fun buildRows() {
                    if (body.childCount > 0) return
                    for (entry in rows.take(rowLimit)) {
                        renderedRows++
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            if (entry.closed) alpha = 0.6f
                            setPaddingRelative(pctW(0.04f), pctH(0.008f), 0, 0)
                        }
                        val top = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        top.addView(TextView(this).startAlignedLtr(Gravity.CENTER_VERTICAL).apply {
                            text = "${entry.network}://${entry.displayHost}:${entry.remotePort}"
                            textSize = DesignTokens.Type.Body
                            typeface = rajdhaniSemiBold
                            ellipsize = TextUtils.TruncateAt.MIDDLE
                            fitText(DesignTokens.Type.Body, lines = 2)
                            setTextColor(palette.onSurface)
                        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                        val ageView = TextView(this).endAligned(Gravity.CENTER_VERTICAL).apply {
                            text = if (entry.closed) L10n.t("Closed")
                            else relativeTime(entry.firstSeenMs)
                            textSize = DesignTokens.Type.Detail
                            maxWidth = (windowWidthPx() * 0.26f).roundToInt()
                            fitText(DesignTokens.Type.Detail, lines = 2)
                            setTextColor(palette.onSurfaceVariant)
                        }
                        top.addView(ageView)
                        if (!entry.closed) {
                            valueUpdaters.add {
                                setTextIfChanged(
                                    ageView,
                                    relativeTime(entry.firstSeenMs),
                                )
                            }
                        }
                        row.addView(top)
                        if (entry.displayHost != entry.remoteHost) {
                            row.addView(
                                TextView(this).startAlignedLtr().apply {
                                    text = entry.remoteHost
                                    textSize = DesignTokens.Type.Detail
                                    ellipsize = TextUtils.TruncateAt.MIDDLE
                                    fitText(DesignTokens.Type.Detail, lines = 2)
                                    setTextColor(palette.onSurfaceVariant)
                                },
                                LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT,
                                ),
                            )
                        }
                        // Rates and totals in two equal columns,
                        // same shape as the app header, nothing
                        // clipped behind ellipsis.
                        val upRate = formatRate(entry.upRate)
                        val downRateEntry = formatRate(entry.downRate)
                        fun entryColumn(
                            total: Long,
                            ratePair: Pair<String, String>,
                            arrow: String,
                            sent: Boolean,
                        ): LinearLayout {
                            val totalView = TextView(this).startAligned().apply {
                                text = L10n.isolateRtl("${bytesText(total)} $arrow")
                                textSize = DesignTokens.Type.Detail
                                fitText(DesignTokens.Type.Detail, lines = 2)
                                typeface = rajdhaniSemiBold
                                setTextColor(palette.onSurface)
                            }
                            val rateView = TextView(this).startAligned().apply {
                                text = L10n.isolateRtl(
                                    "${ratePair.first} " +
                                        "${ratePair.second} $arrow",
                                )
                                textSize = DesignTokens.Type.Detail
                                fitText(DesignTokens.Type.Detail, lines = 2)
                                setTextColor(palette.onSurfaceVariant)
                            }
                            valueUpdaters.add { _ ->
                                val latest = latestEntryById[entry.id]
                                if (latest != null) {
                                    val latestTotal = if (sent) {
                                        latest.upTotal
                                    } else {
                                        latest.downTotal
                                    }
                                    val latestRate = formatRate(
                                        if (sent) latest.upRate
                                        else latest.downRate,
                                    )
                                    setTextIfChanged(
                                        totalView,
                                        L10n.isolateRtl(
                                            "${bytesText(latestTotal)} $arrow",
                                        ),
                                    )
                                    setTextIfChanged(
                                        rateView,
                                        L10n.isolateRtl(
                                            "${latestRate.first} " +
                                                "${latestRate.second} $arrow",
                                        ),
                                    )
                                }
                            }
                            return LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                addView(
                                    totalView,
                                    LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT,
                                    ),
                                )
                                addView(
                                    rateView,
                                    LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT,
                                    ),
                                )
                            }
                        }
                        val entryTotals = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                        }
                        entryTotals.addView(
                            entryColumn(entry.upTotal, upRate, "\u2191", true),
                            LinearLayout.LayoutParams(
                                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                            ),
                        )
                        entryTotals.addView(
                            entryColumn(
                                entry.downTotal, downRateEntry, "\u2193", false,
                            ),
                            LinearLayout.LayoutParams(
                                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                            ),
                        )
                        row.addView(entryTotals)
                        if (exitChip.isNotEmpty()) {
                            row.addView(TextView(this).centerAligned().apply {
                                // Persian country plus Latin
                                // config name: one RTL unit,
                                // never an LTR isolate flipping
                                // flag, country and name order.
                                text = if (L10n.isFa) {
                                    SpannableStringBuilder().apply {
                                        append(BidiPolicy.RLI)
                                        append(exitChip)
                                        append(BidiPolicy.PDI)
                                    }
                                } else {
                                    exitChip
                                }
                                textSize = DesignTokens.Type.Detail
                                fitText(DesignTokens.Type.Detail)
                                setTextColor(palette.onSurfaceVariant)
                                background = rounded(
                                    alphaOf(palette.primary, 0.14f),
                                    DesignTokens.Radius.Chip + 4,
                                )
                                // Full width chip bar: words
                                // exact center, equal padding,
                                // same in RTL.
                                setPadding(pctW(0.03f), pctH(0.005f), pctW(0.03f), pctH(0.005f))
                            }, topMarginParams())
                        }
                        body.addView(row)
                    }
                    if (rows.size > rowLimit) {
                        // A real control, not dead text:
                        // tapping raises the row cap and
                        // re-renders with the rest standing.
                        body.addView(TextView(this@MainActivity).startAligned(Gravity.CENTER_VERTICAL).apply {
                            text = L10n.t("+${rows.size - rowLimit} more")
                            textSize = DesignTokens.Type.Detail
                            typeface = rajdhaniBold
                            setTextColor(palette.primary)
                            minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                            setPaddingRelative(pctW(0.04f), pctH(0.008f), 0, 0)
                            setHapticClickListener {
                                rowLimit += 30
                                lastStructure = null
                                renderNow()
                            }
                        })
                    }
                }
                if (expanded) buildRows()
                header.contentDescription = identity.second +
                    L10n.t(if (expanded) ", expanded" else ", collapsed")
                header.setHapticClickListener {
                    val opening = group.uid !in expandedApps
                    header.contentDescription = identity.second +
                        L10n.t(if (opening) ", expanded" else ", collapsed")
                    expansionSeeded = true
                    preservedConnectionsSeeded = true
                    if (opening) {
                        expandedApps.add(group.uid)
                        buildRows()
                    } else {
                        expandedApps.remove(group.uid)
                    }
                    // Preserved at the tap itself: the tick
                    // render that used to sync it waits out
                    // the expand animation, and a sheet closed
                    // or recreated inside that window lost
                    // the choice.
                    preservedConnectionsExpanded.clear()
                    preservedConnectionsExpanded.addAll(expandedApps)
                    // Rows already exist in place; the next
                    // tick must update values, not rebuild
                    // the list under the finger.
                    tapExpandedSync = true
                    // The guard is a wall-clock deadline, so
                    // it rides the OS animator scale exactly
                    // once through osScaledMs: at scale 2 the
                    // unscaled guard let the tick rebuild
                    // mid-animation, at scale 0 it blocked
                    // renders for a motion that never ran.
                    animatingUntilMs = System.currentTimeMillis() +
                        if (ValueAnimator.areAnimatorsEnabled()) {
                            osScaledMs(
                                (if (opening) {
                                    DesignTokens.Motion.ExpandMs
                                } else {
                                    DesignTokens.Motion.CollapseMs
                                }) + 300L,
                            )
                        } else {
                            0L
                        }
                    animateSubmenuBody(body, opening)
                    chevron.animate().rotation(if (opening) 180f else 0f)
                        .setDuration(
                            // Proportional to the turn left,
                            // in sync with the body reveal.
                            ((if (opening) {
                                DesignTokens.Motion.ExpandMs
                            } else {
                                DesignTokens.Motion.CollapseMs
                            }) * kotlin.math.abs(
                                (if (opening) 180f else 0f) -
                                    chevron.rotation,
                            ) / 180f).toLong().coerceAtLeast(80L),
                        )
                        .setInterpolator(
                            if (opening) DesignTokens.Motion.emphasized()
                            else DesignTokens.Motion.emphasizedAccelerate(),
                        )
                        .start()
                }
                listBox.addView(card, topMarginParams())
            }
            if (skippedGroups > 0) {
                listBox.addView(TextView(this).centerAligned().apply {
                    text = L10n.t("+$skippedGroups more")
                    textSize = DesignTokens.Type.Detail
                    typeface = rajdhaniBold
                    minimumHeight = dp(DesignTokens.Component.MinTouchDp)
                    setTextColor(palette.primary)
                    setPadding(0, pctH(0.01f), 0, pctH(0.01f))
                    setHapticClickListener {
                        groupLimit += 30
                        lastStructure = null
                        renderNow()
                    }
                })
            }
            if (listBox.childCount == 0) {
                listBox.addView(TextView(this).centerAligned().apply {
                    text = L10n.t("No connections")
                    textSize = DesignTokens.Type.Body
                    setTextColor(palette.onSurfaceVariant)
                    setPadding(0, pctH(0.03f), 0, pctH(0.03f))
                })
            }
        }
        val handler = Handler(Looper.getMainLooper())
        var tickScheduled = false
        lateinit var tick: Runnable
        fun scheduleTick() {
            if (tickScheduled || session.isDismissed) return
            tickScheduled = true
            handler.postDelayed(tick, 1000)
        }
        tick = Runnable {
            tickScheduled = false
            if (session.isDismissed) return@Runnable
            // Hidden tab or stopped activity: the tick
            // stops instead of waking every second behind
            // a page nobody sees. Selecting the tab and
            // returning to the app restart it below.
            if (!activityStarted || !page.isShown) return@Runnable
            if (System.currentTimeMillis() >= animatingUntilMs) {
                render()
            }
            scheduleTick()
        }
        renderNow = {
            render()
            scheduleTick()
        }
        page.tag = renderNow
        val restart: () -> Unit = {
            if (!session.isDismissed && page.isShown) {
                render()
                scheduleTick()
            }
        }
        connectionsTickRestart = restart
        scheduleTick()
        session.addOnDismissStarted {
            handler.removeCallbacks(tick)
            tickScheduled = false
            if (connectionsTickRestart === restart) {
                connectionsTickRestart = null
            }
        }
        return page
    }

    /**
     * Bettbox _SpeedGauge grown up (user order, 2026-12-16):
     * 240 degree arc, piecewise marks 0, 5, 10, 50, 100, 250,
     * 500, 750, 1G+. Download rides the outer curve in its
     * legend color; upload rides a second curve inside it, on
     * top of the download curve, in its own legend color, so
     * the finished gauge shows both results at once instead of
     * a fixed download summary. The center then says only
     * DONE, with Mbps under it; the exact numbers stand in the
     * tiles and on the two curves against the scale.
     *
     * While a phase runs the gauge is alive: a tick ring lights
     * with real phase progress under a rotating shimmer, the
     * live curve glows with a bright head and a spark trail,
     * and the delay phase sweeps a scanner instead of filling
     * the Mbps scale with milliseconds. Finishing fires one
     * short particle burst. Every effect stops when the test
     * stops, and animators-off renders the same final curves
     * still. Sizes are fractions of the view itself, so the
     * gauge scales with the sheet on any screen.
     */
    private inner class SpeedGaugeView(
        private val delayColor: Int,
        private val downloadColor: Int,
        private val uploadColor: Int,
    ) : View(this@MainActivity) {
        private var state = SpeedTest.State()
        // Bettbox tweens the gauge fraction over 450 ms; both
        // curves and the center number ride the tween together,
        // so phase changes and the DONE summary arrive as
        // motion, never a jump.
        private var shownLiveBps = 0.0
        private var shownDownloadBps = 0.0
        private var shownUploadBps = 0.0
        private var gaugeAnimator: ValueAnimator? = null
        // Running effects clock, 0..1 looping while a phase
        // runs; the DONE burst is a separate one-shot 0..1.
        private var effectPhase = 0f
        private var effectAnimator: ValueAnimator? = null
        private var burstPhase = 1f
        private var burstAnimator: ValueAnimator? = null
        private val marks = doubleArrayOf(0.0, 5.0, 10.0, 50.0, 100.0, 250.0, 500.0, 750.0, 1000.0)
        private val markLabels = arrayOf("0", "5", "10", "50", "100", "250", "500", "750", "1G+")
        private val arcRect = android.graphics.RectF()
        private val innerRect = android.graphics.RectF()
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = palette.surfaceContainerHigh
        }
        private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = downloadColor
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.onSurfaceVariant
            textAlign = Paint.Align.CENTER
            typeface = rajdhaniSemiBold
        }
        private val phasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.onSurfaceVariant
            textAlign = Paint.Align.CENTER
            typeface = rajdhaniSemiBold
        }
        private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.onSurface
            textAlign = Paint.Align.CENTER
            typeface = rajdhaniBold
        }
        private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = palette.onSurfaceVariant
            textAlign = Paint.Align.CENTER
            typeface = rajdhaniSemiBold
        }

        // Hidden by either road stops the gauge: the tab
        // chain (Connections page over it) or the window
        // (stopped activity, dismissed sheet). Both must
        // stand visible before effects resume.
        private var chainVisible = true
        private var windowVisible = true
        private val gaugeVisible: Boolean
            get() = chainVisible && windowVisible

        private fun runningPhase(): Boolean = when (state.phase) {
            SpeedTest.Phase.CONNECTING -> SpeedTest.running
            SpeedTest.Phase.LATENCY, SpeedTest.Phase.DOWNLOAD,
            SpeedTest.Phase.UPLOAD -> true
            else -> false
        }

        fun setState(newState: SpeedTest.State, animateDone: Boolean = true) {
            val wasDone = state.phase == SpeedTest.Phase.DONE
            state = newState
            val targetLive = when (state.phase) {
                SpeedTest.Phase.DOWNLOAD, SpeedTest.Phase.UPLOAD ->
                    state.speedBps
                else -> 0.0
            }
            val targetDownload = when (state.phase) {
                SpeedTest.Phase.DOWNLOAD -> state.speedBps
                else -> maxOf(state.downloadBps, 0.0)
            }
            val targetUpload = when (state.phase) {
                SpeedTest.Phase.UPLOAD -> state.speedBps
                else -> maxOf(state.uploadBps, 0.0)
            }
            gaugeAnimator?.cancel()
            gaugeAnimator = null
            // Hidden tab: snap and run nothing. The effect
            // loop invalidating a GONE page every frame was
            // pure battery behind the Connections tab.
            val animatorsOn = ValueAnimator.areAnimatorsEnabled() &&
                gaugeVisible
            if (!animatorsOn || (shownLiveBps == targetLive &&
                    shownDownloadBps == targetDownload &&
                    shownUploadBps == targetUpload)
            ) {
                shownLiveBps = targetLive
                shownDownloadBps = targetDownload
                shownUploadBps = targetUpload
            } else {
                val fromLive = shownLiveBps
                val fromDownload = shownDownloadBps
                val fromUpload = shownUploadBps
                gaugeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 450L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener {
                        val t = it.animatedFraction.toDouble()
                        shownLiveBps = fromLive + (targetLive - fromLive) * t
                        shownDownloadBps =
                            fromDownload + (targetDownload - fromDownload) * t
                        shownUploadBps =
                            fromUpload + (targetUpload - fromUpload) * t
                        invalidate()
                    }
                    start()
                }
            }
            // Effects live only while a phase runs. The DONE
            // burst fires once on arrival, never on re-render.
            if (animatorsOn && runningPhase()) {
                if (effectAnimator == null) {
                    effectAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = 1600L
                        repeatCount = ValueAnimator.INFINITE
                        interpolator = android.view.animation.LinearInterpolator()
                        addUpdateListener {
                            effectPhase = it.animatedValue as Float
                            invalidate()
                        }
                        start()
                    }
                }
            } else {
                effectAnimator?.cancel()
                effectAnimator = null
            }
            if (!gaugeVisible) {
                burstAnimator?.cancel()
                burstAnimator = null
                burstPhase = 1f
            }
            if (animateDone && animatorsOn && state.phase == SpeedTest.Phase.DONE && !wasDone) {
                burstAnimator?.cancel()
                burstPhase = 0f
                burstAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 900L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener {
                        burstPhase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
            invalidate()
        }

        override fun onVisibilityChanged(
            changedView: View, visibility: Int,
        ) {
            super.onVisibilityChanged(changedView, visibility)
            val was = gaugeVisible
            chainVisible = visibility == View.VISIBLE
            setGaugeVisible(was)
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            val was = gaugeVisible
            windowVisible = visibility == View.VISIBLE
            setGaugeVisible(was)
        }

        private fun setGaugeVisible(wasVisible: Boolean) {
            if (gaugeVisible == wasVisible) return
            if (!gaugeVisible) {
                // Stop whole and snap through setState, so
                // the return shows standing values, never a
                // frozen mid-tween or a stale burst.
                gaugeAnimator?.cancel()
                gaugeAnimator = null
                effectAnimator?.cancel()
                effectAnimator = null
                burstAnimator?.cancel()
                burstAnimator = null
                burstPhase = 1f
                setState(state, animateDone = false)
            } else {
                // Back on screen: effects resume if a phase
                // still runs, values tween from standing.
                setState(state, animateDone = false)
            }
        }

        override fun onDetachedFromWindow() {
            gaugeAnimator?.cancel()
            gaugeAnimator = null
            effectAnimator?.cancel()
            effectAnimator = null
            burstAnimator?.cancel()
            burstAnimator = null
            burstPhase = 1f
            // Snap shown values to the standing state, the
            // same road as hiding: a reattach must not
            // resume a tween cancelled mid-flight.
            chainVisible = false
            setState(state, animateDone = false)
            super.onDetachedFromWindow()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (isShown) {
                chainVisible = true
                setState(state, animateDone = false)
            }
        }

        private fun fraction(bps: Double): Float {
            val mbps = bps / 1e6
            if (mbps <= 0) return 0f
            val segments = marks.size - 1
            for (i in 0 until segments) {
                if (mbps <= marks[i + 1]) {
                    return ((i + (mbps - marks[i]) / (marks[i + 1] - marks[i])) / segments).toFloat()
                }
            }
            return 1f
        }

        private fun withAlpha(color: Int, alpha: Int): Int =
            (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

        // One curve: soft glow under, solid legend color over,
        // bright head with a white core and, while its phase
        // runs, a spark trail falling behind the head.
        private fun drawCurve(
            canvas: Canvas,
            rect: android.graphics.RectF,
            cx: Float,
            cy: Float,
            radius: Float,
            stroke: Float,
            bps: Double,
            color: Int,
            live: Boolean,
            size: Float,
        ) {
            val sweep = 240f * fraction(bps)
            if (sweep <= 0f) return
            glowPaint.color = withAlpha(color, if (live) 90 else 55)
            glowPaint.strokeWidth = stroke * 1.9f
            canvas.drawArc(rect, 150f, sweep, false, glowPaint)
            valuePaint.color = color
            valuePaint.strokeWidth = stroke
            canvas.drawArc(rect, 150f, sweep, false, valuePaint)
            val headAngle = Math.toRadians((150f + sweep).toDouble())
            val hx = cx + (radius * kotlin.math.cos(headAngle)).toFloat()
            val hy = cy + (radius * kotlin.math.sin(headAngle)).toFloat()
            if (live) {
                // Spark trail: deterministic sparks shed behind
                // the head, drifting outward as they fade.
                for (i in 0 until 14) {
                    val seed = (i * 0.618034f + effectPhase) % 1f
                    val back = seed * 0.16f
                    val ang = Math.toRadians(
                        (150f + sweep * (1f - back)).toDouble(),
                    )
                    val rr = radius + (seed - 0.5f) * stroke * 1.6f
                    dotPaint.color = withAlpha(
                        color, ((1f - seed) * 190f).toInt(),
                    )
                    canvas.drawCircle(
                        cx + (rr * kotlin.math.cos(ang)).toFloat(),
                        cy + (rr * kotlin.math.sin(ang)).toFloat(),
                        size * 0.008f * (1f - seed * 0.6f),
                        dotPaint,
                    )
                }
                val pulse = 1f + 0.25f *
                    kotlin.math.sin(effectPhase * 6.2831855f)
                dotPaint.color = withAlpha(color, 110)
                canvas.drawCircle(hx, hy, stroke * 0.95f * pulse, dotPaint)
            }
            dotPaint.color = color
            canvas.drawCircle(hx, hy, stroke * 0.52f, dotPaint)
            dotPaint.color = Color.WHITE
            canvas.drawCircle(hx, hy, stroke * 0.24f, dotPaint)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val size = minOf(width, height).toFloat()
            val cx = width / 2f
            val cy = height * 0.54f
            val radius = size * 0.38f
            val stroke = size * 0.075f
            val phaseColor = when (state.phase) {
                SpeedTest.Phase.LATENCY, SpeedTest.Phase.CONNECTING ->
                    delayColor
                SpeedTest.Phase.UPLOAD -> uploadColor
                else -> downloadColor
            }
            val running = runningPhase() && effectAnimator != null

            // Tick ring outside the curves: ticks light with
            // real phase progress, a shimmer wave runs over
            // them while the phase runs.
            val tickRadius = radius + stroke * 1.05f
            tickPaint.strokeWidth = size * 0.008f
            val ticks = 48
            for (i in 0 until ticks) {
                val at = i.toFloat() / (ticks - 1)
                val angle = Math.toRadians((150.0 + 240.0 * at))
                val lit = running && at <= state.progress
                val wave = if (running) {
                    0.5f + 0.5f * kotlin.math.sin(
                        (at - effectPhase) * 12.566371f,
                    )
                } else {
                    0f
                }
                tickPaint.color = when {
                    lit -> withAlpha(phaseColor, (120 + 120 * wave).toInt())
                    running -> withAlpha(phaseColor, (26 + 44 * wave).toInt())
                    state.phase == SpeedTest.Phase.DONE ->
                        withAlpha(downloadColor, 70)
                    else -> withAlpha(palette.onSurfaceVariant, 34)
                }
                val inner = tickRadius - size * 0.016f
                val outer = tickRadius + size * 0.016f
                canvas.drawLine(
                    cx + (inner * kotlin.math.cos(angle)).toFloat(),
                    cy + (inner * kotlin.math.sin(angle)).toFloat(),
                    cx + (outer * kotlin.math.cos(angle)).toFloat(),
                    cy + (outer * kotlin.math.sin(angle)).toFloat(),
                    tickPaint,
                )
            }

            // Tracks: download outer, upload inner on top of it.
            val rect = arcRect.apply {
                set(cx - radius, cy - radius, cx + radius, cy + radius)
            }
            val innerRadius = radius - stroke * 1.45f
            val innerStroke = stroke * 0.58f
            val iRect = innerRect.apply {
                set(
                    cx - innerRadius, cy - innerRadius,
                    cx + innerRadius, cy + innerRadius,
                )
            }
            trackPaint.strokeWidth = stroke
            trackPaint.color = palette.surfaceContainerHigh
            canvas.drawArc(rect, 150f, 240f, false, trackPaint)
            trackPaint.strokeWidth = innerStroke
            trackPaint.color = withAlpha(uploadColor, 42)
            canvas.drawArc(iRect, 150f, 240f, false, trackPaint)

            // Delay scanner: a sweeping needle with a fading
            // tail inside the empty scale, never a filled arc,
            // because milliseconds are not Mbps.
            if (running && (state.phase == SpeedTest.Phase.LATENCY ||
                    state.phase == SpeedTest.Phase.CONNECTING)
            ) {
                val sweepAt = 0.5f + 0.5f *
                    kotlin.math.sin(effectPhase * 6.2831855f)
                for (i in 0 until 18) {
                    val back = i / 18f * 0.14f
                    val at = (sweepAt - back).coerceIn(0f, 1f)
                    val angle = Math.toRadians((150.0 + 240.0 * at))
                    dotPaint.color = withAlpha(
                        delayColor, ((1f - i / 18f) * 200f).toInt(),
                    )
                    canvas.drawCircle(
                        cx + (radius * kotlin.math.cos(angle)).toFloat(),
                        cy + (radius * kotlin.math.sin(angle)).toFloat(),
                        size * 0.011f * (1f - i / 36f),
                        dotPaint,
                    )
                }
            }

            drawCurve(
                canvas, rect, cx, cy, radius, stroke,
                shownDownloadBps, downloadColor,
                live = running && state.phase == SpeedTest.Phase.DOWNLOAD,
                size = size,
            )
            drawCurve(
                canvas, iRect, cx, cy, innerRadius, innerStroke,
                shownUploadBps, uploadColor,
                live = running && state.phase == SpeedTest.Phase.UPLOAD,
                size = size,
            )

            // DONE burst: one ring of sparks in both legend
            // colors expanding off the curves and fading.
            if (burstPhase < 1f) {
                for (i in 0 until 36) {
                    val angle = Math.toRadians((150.0 + 240.0 * i / 35.0))
                    val rr = radius + stroke * (0.6f + burstPhase * 2.2f)
                    dotPaint.color = withAlpha(
                        if (i % 2 == 0) downloadColor else uploadColor,
                        ((1f - burstPhase) * 220f).toInt(),
                    )
                    canvas.drawCircle(
                        cx + (rr * kotlin.math.cos(angle)).toFloat(),
                        cy + (rr * kotlin.math.sin(angle)).toFloat(),
                        size * 0.010f * (1f - burstPhase * 0.5f),
                        dotPaint,
                    )
                }
            }

            markPaint.textSize = size * 0.052f
            val markRadius = innerRadius - innerStroke * 1.5f
            for (i in marks.indices) {
                val angle = Math.toRadians((150.0 + 240.0 * i / (marks.size - 1)))
                val x = cx + (markRadius * kotlin.math.cos(angle)).toFloat()
                val y = cy + (markRadius * kotlin.math.sin(angle)).toFloat() + markPaint.textSize * 0.35f
                canvas.drawText(markLabels[i], x, y, markPaint)
            }

            if (state.phase == SpeedTest.Phase.DONE) {
                // Finished: the middle says only DONE, Mbps
                // stands under it, both curves carry the two
                // results against the scale.
                numberPaint.textSize = size * 0.115f
                numberPaint.color = palette.onSurface
                canvas.drawText(
                    L10n.t("Done"), cx, cy + size * 0.055f, numberPaint,
                )
                unitPaint.textSize = size * 0.055f
                canvas.drawText("Mbps", cx, cy + size * 0.14f, unitPaint)
                return
            }

            val phaseLabel = L10n.t(when (state.phase) {
                SpeedTest.Phase.CONNECTING ->
                    if (SpeedTest.running) "Connecting" else "Ready"
                SpeedTest.Phase.LATENCY -> "Delay"
                SpeedTest.Phase.DOWNLOAD -> "Download"
                SpeedTest.Phase.UPLOAD -> "Upload"
                SpeedTest.Phase.DONE -> "Done"
                SpeedTest.Phase.FAILED -> "Failed"
            })
            phasePaint.textSize = size * 0.058f
            phasePaint.color = if (running) phaseColor
                else palette.onSurfaceVariant
            // Canvas text fits its measure: shrink toward
            // the floor inside the inner curve instead of
            // crossing it on a narrow sheet.
            val phaseDesired = phasePaint.measureText(phaseLabel)
            val phaseAvailable = size * 0.62f
            if (phaseDesired > phaseAvailable) {
                phasePaint.textSize = (phasePaint.textSize *
                    phaseAvailable / phaseDesired)
                    .coerceAtLeast(size * 0.058f * 0.6f)
            }
            canvas.drawText(phaseLabel, cx, cy - size * 0.045f, phasePaint)
            val liveBps = shownLiveBps
            val mbps = liveBps / 1e6
            val delayPhase = state.phase == SpeedTest.Phase.LATENCY
            val number = when {
                delayPhase && state.latencyMs > 0 ->
                    String.format(Locale.US, "%.0f", state.latencyMs)
                delayPhase -> "-"
                liveBps <= 0 -> "-"
                mbps >= 1000 -> String.format(Locale.US, "%.2f", mbps / 1000)
                else -> String.format(Locale.US, "%.1f", mbps)
            }
            numberPaint.textSize = size * 0.13f
            numberPaint.color = palette.onSurface
            val numberDesired = numberPaint.measureText(number)
            val numberAvailable = size * 0.62f
            if (numberDesired > numberAvailable) {
                numberPaint.textSize = (numberPaint.textSize *
                    numberAvailable / numberDesired)
                    .coerceAtLeast(size * 0.13f * 0.6f)
            }
            canvas.drawText(
                L10n.gaugeNumber(number), cx,
                cy + size * 0.085f, numberPaint,
            )
            unitPaint.textSize = size * 0.055f
            canvas.drawText(
                when {
                    delayPhase -> "ms"
                    mbps >= 1000 -> "Gbps"
                    else -> "Mbps"
                },
                cx, cy + size * 0.155f, unitPaint,
            )
        }
    }

    // ---------------------------------------------------------- cleanness sheet
    // The proven exit's IP detail and safety score, live in
    // place while open; checking rides the tunnel, never a
    // side road around it.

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
        if (cleannessSheetOpen) return
        cleannessSheetOpen = true
        registerOverlay(OverlayKind.CLEANNESS)
        // Opens at the shared default height; the handle drags up
        // to fullscreen, down to shrink and then
        // close. The sheet itself is already edge to edge
        // (SheetSession).
        val session = SheetSession(
            DesignTokens.Component.SheetDefaultFraction,
            DesignTokens.Component.SheetFullscreenFraction,
        )
        val sheet = session.sheet
        // Fraction padding, wider cards than the other sheets (user
        // ruling, 2026-12-10): 4% of the width each side.
        sheet.setPadding(pctW(0.04f), 0, pctW(0.04f), 0)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Live, not a snapshot: the sheet re-renders in place
        // when the serving exit or its score changes under it,
        // instead of standing on the old exit's IP and score.
        // Same session, same scroll: no dismiss-and-reopen.
        var shownKey: String? = null
        var checking = preservedCleanness?.checking == true &&
            preservedCleanness?.polledIp == Engine.exitIp &&
            Engine.phase == Engine.Phase.CONNECTED
        var restoredCheckPending = checking
        registerOverlay(OverlayKind.CLEANNESS) {
            preservedCleanness = PreservedCleanness(
                scrollY = (content.parent as? ScrollView)?.scrollY ?: 0,
                checking = checking,
                polledIp = Engine.exitIp,
            )
        }
        fun stateKey(): String {
            val risk = Engine.exitRisk
            return listOf(
                Engine.phase.name, Engine.exitIp,
                risk?.ip ?: "", risk?.fraudScore?.toString() ?: "",
                risk?.fetchedAtMs?.toString() ?: "",
            ).joinToString("|")
        }
        fun renderContent() {
        shownKey = stateKey()
        content.removeAllViews()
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
                setPaddingRelative(pctW(0.035f), 0, 0, 0)
            }
            texts.addView(TextView(this).startAligned().apply {
                text = L10n.t("Not connected")
                textSize = DesignTokens.Type.Status
                typeface = rajdhaniBold
                setTextColor(palette.onSurface)
            })
            texts.addView(TextView(this).startAligned().apply {
                text = L10n.t("Connect first. The exit's IP information appears here.")
                textSize = DesignTokens.Type.Detail
                setTextColor(palette.onSurfaceVariant)
                setLineSpacing(0f, 1.25f)
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            card.addView(row)
            content.addView(card, topMarginParams())
            return
        }

        // A score stands only for the IP it was fetched for.
        // If it is not the current proven exit IP, it is a
        // previous exit's score and renders as unscored for
        // this exit, never as this exit's cleanness.
        val risk = Engine.exitRisk?.takeIf { it.ip == Engine.exitIp }
        if (risk == null) {
            if (Engine.exitIp.isNotEmpty()) content.addView(ipCard(Engine.exitIp))
            val card = cleanCard()
            val unscoredNote = TextView(this).startAligned().apply {
                text = L10n.t("This exit has not been scored yet.")
                textSize = DesignTokens.Type.Body
                typeface = rajdhaniSemiBold
                setTextColor(palette.onSurface)
            }
            card.addView(unscoredNote)
            val checkNow = Button(this).centerAligned().apply {
                text = L10n.t("Check now")
                textSize = DesignTokens.Type.Body
                fitText(DesignTokens.Type.Body)
                typeface = rajdhaniBold
                isAllCaps = false
                setTextColor(palette.onPrimary)
                val states = StateListDrawable()
                states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
                states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
                background = RippleDrawable(ColorStateList.valueOf(rippleOf(palette.onPrimary)), states, rounded(palette.onPrimary, DesignTokens.Radius.Full))
                setHapticClickListener {
                    if (restoredCheckPending) {
                        restoredCheckPending = false
                    } else {
                        Engine.checkCleannessNow()
                    }
                    checking = true
                    // Stay and show the work: the button disables
                    // and the score renders in place when it
                    // lands. The wait is bounded near the engine's
                    // own proof timeout, then the button returns.
                    isEnabled = false
                    text = L10n.t("Checking...")
                    unscoredNote.text = L10n.t("Checking this exit through the connection.")
                    var tries = 0
                    val polledIp = Engine.exitIp
                    var pollCancelled = false
                    session.addOnDismissStarted { pollCancelled = true }
                    val poll = object : Runnable {
                        override fun run() {
                            // A closed sheet stays closed: the poll
                            // never reopens it, and a score for a
                            // different exit is not this sheet's.
                            if (pollCancelled || session.isDismissed ||
                                !alive() || !isAttachedToWindow
                            ) {
                                return
                            }
                            tries++
                            when {
                                // The score itself must name the
                                // polled IP: a previous exit's
                                // risk standing while the exit
                                // IP matches is not this exit's
                                // score landing.
                                Engine.exitRisk?.ip == polledIp &&
                                    Engine.exitIp == polledIp -> {
                                    pollCancelled = true
                                    checking = false
                                    renderContent()
                                }
                                Engine.exitIp != polledIp -> {
                                    pollCancelled = true
                                    checking = false
                                    renderContent()
                                }
                                Engine.phase != Engine.Phase.CONNECTED || tries >= 30 -> {
                                    checking = false
                                    isEnabled = true
                                    text = L10n.t("Check now")
                                    unscoredNote.text = L10n.t("No score came back. This exit has not been scored yet.")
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
            if (restoredCheckPending) {
                checkNow.post {
                    if (restoredCheckPending) {
                        suppressHapticOnce = checkNow
                        checkNow.performClick()
                    }
                }
            }
            return
        }

        content.addView(ipCard(risk.ip))
        content.addView(scoreCard(risk), topMarginParams())
        addCheckGroups(content, risk)
        content.addView(infoCard(risk), topMarginParams())
        // Bettbox's IpRiskSource: right aligned, small, quiet.
        content.addView(
            TextView(this).endAligned().apply {
                text = L10n.t("Source: Scamalytics")
                textSize = DesignTokens.Type.Small
                setTextColor(palette.onSurfaceVariant)
                alpha = 0.8f
                setPaddingRelative(0, pctH(0.012f), pctW(0.01f), pctH(0.012f))
            },
            // MATCH_PARENT so END gravity is real placement,
            // not a wrap-width no-op (2026-12-25).
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        }
        cleannessSheetSync = {
            if (session.isDismissed) {
                cleannessSheetSync = null
            } else if (!checking && stateKey() != shownKey) {
                val scrollView = content.parent as? ScrollView
                val y = scrollView?.scrollY ?: 0
                renderContent()
                scrollView?.post { scrollView.scrollTo(0, y) }
            }
        }
        session.addOnDismissStarted { cleannessSheetSync = null }
        session.addOnDismissed {
            cleannessSheetOpen = false
            unregisterOverlay(OverlayKind.CLEANNESS)
        }
        renderContent()
        finishSheet(session, content, OverlayKind.CLEANNESS)
        staggerIn(content)
    }

    /**
     * The Settings chrome for a centered panel: fixed header row
     * (title, X close) above a scroll capped at a height fraction,
     * inside the CenterPanelSession card. Scrim tap, back and the
     * X all take the session's one animated dismissal.
     */
    private fun finishCenterPanel(
        session: CenterPanelSession,
        title: String,
        content: LinearLayout,
        kind: OverlayKind? = null,
    ) {
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            sheetTitle(title),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        headerRow.addView(
            panelIconButton(R.drawable.ic_close, "Close") { session.dismiss() },
            LinearLayout.LayoutParams(
                dp(DesignTokens.Component.MinTouchDp),
                dp(DesignTokens.Component.MinTouchDp),
            ),
        )
        session.panel.addView(headerRow)
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (session.stretchedToTop &&
                    MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
                ) {
                    // Stretched landscape menu: the scroll fills
                    // the panel under the fixed header.
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    return
                }
                // Header and chrome keep their room: the panel
                // fits a landscape or split window whole.
                val cap = minOf(
                    pctH(0.70f),
                    (pctH(0.94f) - dp(120)).coerceAtLeast(dp(96)),
                    if (MeasureSpec.getMode(heightMeasureSpec) ==
                        MeasureSpec.UNSPECIFIED
                    ) {
                        Int.MAX_VALUE
                    } else {
                        MeasureSpec.getSize(heightMeasureSpec)
                    },
                )
                val capped = MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            // Same no-band road as the sheets: end padding
            // inside the scroll, panel bottom padding zero
            // below, so content never clips above an empty
            // band at the panel bottom.
            clipToPadding = false
            setPadding(0, 0, 0, dp(DesignTokens.Space.S2))
        }
        session.panel.setPadding(
            session.panel.paddingLeft, session.panel.paddingTop,
            session.panel.paddingRight, 0,
        )
        scroll.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        if (kind != null) {
            scroll.setOnScrollChangeListener { _, _, y, _, _ ->
                preservedScrollY[kind] = y
            }
            val y = preservedScrollY[kind] ?: 0
            if (y > 0) scroll.post { scroll.scrollTo(0, y) }
        }
        if (session.stretchedToTop) {
            session.panel.addView(
                scroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
                ),
            )
        } else {
            session.panel.addView(scroll)
        }
        session.show()
    }

    /**
     * Content in the sheet scroll, with an optional [footer]
     * pinned below it, outside the scroll, for controls that
     * must stay reachable however long the content runs (the
     * update dialogue's buttons). No footer, the sheet is
     * exactly what it was: handle, then the weighted scroll.
     */
    private fun finishSheet(
        session: SheetSession,
        content: LinearLayout,
        kind: OverlayKind? = null,
        footer: View? = null,
    ): ScrollView {
        val scroll = SheetScrollView(session).apply {
            // End padding inside the scrolled content, no
            // clip dam: the last row rests clear and scrolls
            // to the sheet edge instead of hard-clipping
            // above a dead band, worst for taller Persian
            // rows (2026-12-25).
            addView(content)
        }
        session.registerEndPaddedScroll(scroll)
        session.sheet.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        if (footer != null) {
            session.registerEndPaddedFooter(footer)
            session.sheet.addView(
                footer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = pctH(0.014f) },
            )
        }
        if (kind != null) {
            scroll.setOnScrollChangeListener { _, _, y, _, _ ->
                preservedScrollY[kind] = y
            }
        }
        session.show()
        if (kind != null) {
            val y = preservedScrollY[kind] ?: 0
            if (y > 0) scroll.post { scroll.scrollTo(0, y) }
        }
        return scroll
    }

    /**
     * A small dialogue's body in a capped scroll: in a
     * short landscape or split window at large font the
     * direct children clipped inside the panel cap and
     * the button stood unreachable. The scroll takes
     * the squeeze, title and buttons stay pinned.
     */
    private fun cappedDialogScroll(body: View): ScrollView =
        object : ScrollView(this) {
            override fun onMeasure(
                widthMeasureSpec: Int,
                heightMeasureSpec: Int,
            ) {
                val cap = minOf(
                    pctH(0.55f),
                    (pctH(0.94f) - dp(160)).coerceAtLeast(dp(64)),
                )
                super.onMeasure(
                    widthMeasureSpec,
                    MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST),
                )
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(0, 0, 0, dp(DesignTokens.Space.S2))
            addView(
                body,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

    private fun sheetTitle(text: String): TextView = TextView(this).startAligned().apply {
        this.text = L10n.t(text)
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
    private fun eyebrow(text: String, color: Int = palette.onSurfaceVariant): TextView = TextView(this).startAligned().apply {
        this.text = L10n.t(text)
        textSize = DesignTokens.Type.Label
        typeface = rajdhaniBold
        letterSpacing = if (L10n.language == L10n.ENGLISH) 0.14f else 0f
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
                gradientRadius = layoutDp(340).toFloat()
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
            if (!alive() || !content.isAttachedToWindow) return@post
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
            setPaddingRelative(pctW(0.035f), 0, 0, 0)
        }
        texts.addView(
            eyebrow("IP ADDRESS"),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        texts.addView(TextView(this).startAligned().apply {
            text = ip
            textSize = DesignTokens.Type.SheetTitle
            typeface = rajdhaniBold
            setTextColor(palette.onSurface)
            fitText(DesignTokens.Type.SheetTitle)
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
            // The score fraction is one Latin technical
            // unit; RTL child order read it backwards in
            // Persian (2026-12-25).
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        val number = TextView(this).startAligned().apply {
            text = safety.toString()
            textSize = 56f
            typeface = rajdhaniBold
            setTextColor(tone)
            includeFontPadding = false
            runCatching { fontFeatureSettings = "tnum" }
        }
        numberRow.addView(number)
        numberRow.addView(TextView(this).startAligned().apply {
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
        right.addView(TextView(this).centerAligned().apply {
            text = L10n.t(when (risk.level) {
                Cleanness.Level.LOW -> "Low risk"
                Cleanness.Level.MEDIUM -> "Medium risk"
                Cleanness.Level.HIGH -> "High risk"
                Cleanness.Level.VERY_HIGH -> "Very high risk"
            })
            textSize = DesignTokens.Type.Detail
            typeface = rajdhaniBold
            setTextColor(tone)
            // Centered in the pill itself (user screenshot
            // 2026-12-25): the column stretches the pill to
            // the wider fraud line under it, and default
            // start gravity left the words hugging the
            // start edge with the spare width at the end.
            // Center gravity is physical, so Persian
            // mirrors the column and the words stay exact
            // center either way.
            setPadding(dp(DesignTokens.Space.S1 + 4), dp(6), dp(DesignTokens.Space.S1 + 4), dp(6))
            background = rounded(alphaOf(scoreColor, 0.16f), DesignTokens.Radius.Full, alphaOf(scoreColor, 0.5f))
        })
        right.addView(TextView(this).endAligned().apply {
            text = L10n.t("Fraud score ${risk.fraudScore}")
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
            setPaddingRelative(0, dp(6), dp(2), 0)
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
                dp(DesignTokens.Component.BarMarkerDp),
            ).apply { setMargins(0, pctH(0.015f), 0, 0) },
        )
        val ends = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(DesignTokens.Space.S1), 0, 0)
        }
        ends.addView(TextView(this).startAligned().apply {
            text = L10n.t("High risk")
            textSize = DesignTokens.Type.Small
            setTextColor(palette.onSurfaceVariant)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        ends.addView(TextView(this).endAligned().apply {
            text = L10n.t("Low risk")
            textSize = DesignTokens.Type.Small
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
                eyebrow(if (L10n.language == L10n.ENGLISH) title.uppercase(Locale.US) else L10n.t(title)),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            val hits = checks.count { it.hit == true }
            headRow.addView(TextView(this).startAligned().apply {
                text = L10n.t(when {
                    isHomeCase -> "Residential"
                    hits > 0 -> "$hits flagged"
                    else -> "Clear"
                })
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
            // Icon and label as one group, exact center
            // with symmetric start and end padding: the
            // old 9/11 split sat the group off center,
            // mirrored wrong in Persian.
            gravity = Gravity.CENTER
            setPaddingRelative(dp(11), dp(6), dp(11), dp(6))
            background = rounded(fill, DesignTokens.Radius.Full, stroke)
        }
        if (hit == null && !home) {
            chip.addView(TextView(this).startAligned().apply {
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
        chip.addView(TextView(this).startAligned().apply {
            text = L10n.t(label)
            textSize = DesignTokens.Type.Detail
            if (hit == true || home) typeface = rajdhaniBold
            setTextColor(textColor)
            setPaddingRelative(dp(5), 0, 0, 0)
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
        fun cell(label: String, value: CharSequence): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(eyebrow(if (L10n.language == L10n.ENGLISH) label.uppercase(Locale.US) else L10n.t(label)))
            addView(TextView(this@MainActivity).startAligned().apply {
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
                isolateFlagLabel(
                    countryFlagLabel(
                        DesignTokens.Type.Detail *
                            resources.displayMetrics.scaledDensity,
                        risk.countryCode,
                        L10n.countryName(risk.countryCode, risk.countryName),
                    ),
                )
            risk.countryName != null -> risk.countryName
            risk.countryCode != null -> countryFlagLabel(
                DesignTokens.Type.Detail *
                    resources.displayMetrics.scaledDensity,
                risk.countryCode, Countries.nameOf(risk.countryCode),
            )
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
                cell("Province / City", provinceCity).apply { setPaddingRelative(pctW(0.04f), 0, 0, 0) },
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

    /**
     * Always-on is Android's switch: disconnecting here would
     * only be undone by the system restarting WayOut, so the
     * power key explains and offers VPN settings instead of
     * painting a disconnect that never lands.
     */
    private var alwaysOnDialogOpen = false

    private fun showAlwaysOnDialog() {
        if (!alive() || alwaysOnDialogOpen) return
        alwaysOnDialogOpen = true
        registerOverlay(OverlayKind.ALWAYS_ON)
        val session = CenterPanelSession(stretchMenu = false)
        session.addOnDismissed {
            alwaysOnDialogOpen = false
            unregisterOverlay(OverlayKind.ALWAYS_ON)
        }
        val panel = session.panel
        panel.addView(sheetTitle("Always-on VPN"))
        panel.addView(cappedDialogScroll(TextView(this).startAligned().apply {
            text = L10n.t(
                "Android keeps WayOut connected and will restart it. " +
                    "Turn off Always-on VPN for WayOut in Android VPN " +
                    "settings to disconnect.",
            )
            textSize = DesignTokens.Type.Body
            setTextColor(palette.onSurface)
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(8), 0, 0)
        }))
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val laterButton = Button(this).centerAligned().apply {
            text = L10n.t("Later")
            textSize = DesignTokens.Type.Body
            fitText(DesignTokens.Type.Body)
            typeface = rajdhaniBold
            isAllCaps = false
            setTextColor(palette.onSecondaryContainer)
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            minWidth = 0
            setPadding(pctW(0.06f), 0, pctW(0.06f), 0)
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onSecondaryContainer)),
                rounded(palette.secondaryContainer, DesignTokens.Radius.Full, palette.outlineVariant),
                rounded(Color.WHITE, DesignTokens.Radius.Full),
            )
            setHapticClickListener { session.dismiss() }
        }
        addPressScale(laterButton)
        buttons.addView(
            laterButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val settingsButton = Button(this).centerAligned().apply {
            text = L10n.t("VPN settings")
            textSize = DesignTokens.Type.Body
            fitText(DesignTokens.Type.Body)
            typeface = rajdhaniBold
            isAllCaps = false
            setTextColor(palette.onPrimary)
            minHeight = dp(DesignTokens.Component.MinTouchDp)
            minWidth = 0
            setPadding(pctW(0.06f), 0, pctW(0.06f), 0)
            val states = StateListDrawable()
            states.addState(intArrayOf(android.R.attr.state_pressed), rounded(palette.primaryPressed, DesignTokens.Radius.Full))
            states.addState(intArrayOf(), rounded(palette.primary, DesignTokens.Radius.Full))
            background = RippleDrawable(
                ColorStateList.valueOf(rippleOf(palette.onPrimary)),
                states,
                rounded(palette.onPrimary, DesignTokens.Radius.Full),
            )
            setHapticClickListener {
                val opened = runCatching {
                    startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
                }.isSuccess
                if (!opened) {
                    runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                }
                session.dismiss()
            }
        }
        addPressScale(settingsButton)
        buttons.addView(
            settingsButton,
            LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { marginStart = dp(DesignTokens.Space.S2) },
        )
        panel.addView(buttons, topMarginParams())
        session.show()
    }

    // ---------------------------------------------------------- power toggle and log share
    // One stop source among equals: this key, the notification
    // and the tile all send the same service actions, and the
    // newest power generation wins. Always-on refuses here and
    // explains instead of painting a disconnect Android undoes.
    private fun toggle() {
        // Apparent state first, job behind it (user order
        // 2026-12-16): the whole screen takes the pressed
        // state in this same press. Disconnect reads initial
        // off at once, status, traffic and rings included,
        // while teardown runs in the background, whether the
        // session was connected, still connecting, or in the
        // middle of changing exit. Connect reads connecting
        // at once while startup, or a pending start behind
        // teardown, runs behind it.
        //
        // Direction is the apparent state, always: repeated
        // consecutive pushes reverse the standing intent no
        // matter how long teardown or startup takes, and the
        // power intent generation makes the last push the
        // only one that stands. The service executes it
        // exactly: a start behind teardown is recorded
        // pending, a stop cancels that pending start, and a
        // stale generation can never move intent backward.
        // A FAILED engine with no paint standing reconnects,
        // never a STOP into a dead session; the blocking
        // hold reads active, the key disconnects and releases
        // traffic, Retry is the pill.
        val phase = Engine.phase
        val shown = apparentPhase()
        val active = when {
            optimisticPhase != null ->
                shown != Engine.Phase.OFF && shown != Engine.Phase.FAILED
            phase == Engine.Phase.FAILED && Engine.blockingHold -> true
            phase == Engine.Phase.FAILED -> false
            else -> shown != Engine.Phase.OFF
        }
        if (active && Engine.alwaysOnActive) {
            showAlwaysOnDialog()
            return
        }
        // A blocking announcement unresolved, or its Support
        // flow still open, holds power: no connect until it
        // is dismissed or the donation dialogue closes. The
        // modal already covers the key; this gate covers the
        // launch gap and every road that reaches toggle
        // without a touch. Disconnect never waits.
        if (!active && announcementPowerBlocked()) {
            offerBlockingAnnouncement()
            return
        }
        optimisticFrom = phase
        optimisticPhase = if (active) Engine.Phase.OFF else Engine.Phase.ENTRY
        optimisticAtMs = android.os.SystemClock.elapsedRealtime()
        optimisticPowerGen = Engine.claimPowerIntent(!active)
        optimisticEngineGen = Engine.sessionGeneration()
        if (active) {
            // The speed test belonged to the exit being left:
            // it resets in the disconnect press itself, not
            // when teardown lands behind it.
            SpeedTest.cancel()
        } else {
            stopConnectGauge()
        }
        refresh()
        if (active) {
            startService(
                Intent(this, WayOutVpnService::class.java)
                    .setAction(WayOutVpnService.ACTION_STOP)
                    .putExtra(
                        WayOutVpnService.EXTRA_POWER_GENERATION,
                        optimisticPowerGen,
                    )
                    .putExtra(WayOutVpnService.EXTRA_STOP_SOURCE, "user"),
            )
            return
        }
        // Proxy only needs no VPN permission, PattNG mode road.
        val prepare = if (Engine.isVpnMode(this)) VpnService.prepare(this) else null
        if (prepare != null) {
            pendingPermissionPowerGen = optimisticPowerGen
            startActivityForResult(prepare, 1)
        } else {
            startEngine(optimisticPowerGen)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqQrScan) {
            // PattNG's SCAN_RESULT lands in the add dialog's blank.
            val target = pendingScanTarget ?: addSubscriptionBlank
            pendingScanTarget = null
            val text = data?.getStringExtra("SCAN_RESULT")
            if (resultCode == RESULT_OK && !text.isNullOrEmpty()) {
                val scanned = text.trim()
                preservedAddSubscription = PreservedAddSubscription(
                    scanned, scanned.length, scanned.length,
                )
                if (target != null && target.isAttachedToWindow) {
                    target.setText(scanned)
                    target.setSelection(target.text.length)
                }
            }
            return
        }
        if (requestCode == 1 && resultCode == RESULT_OK) {
            // Only the standing intent starts: a newer push
            // from tile or notification while the permission
            // sheet stood supersedes this grant.
            if (pendingPermissionPowerGen == Engine.powerIntentGeneration() &&
                Engine.powerDesiredActive
            ) {
                startEngine(pendingPermissionPowerGen)
            }
            pendingPermissionPowerGen = 0
        } else if (requestCode == 1) {
            // Permission refused: the painted connecting state was
            // never real, hand paint back to the engine phase,
            // unless a newer intent already superseded it.
            if (pendingPermissionPowerGen == Engine.powerIntentGeneration()) {
                optimisticPhase = null
                optimisticFrom = null
            }
            pendingPermissionPowerGen = 0
            refresh()
        }
    }

    private fun startEngine(powerGen: Int) {
        requestNotificationsIfNeeded()
        val intent = Intent(this, WayOutVpnService::class.java)
            .setAction(WayOutVpnService.ACTION_START)
            .putExtra(WayOutVpnService.EXTRA_POWER_GENERATION, powerGen)
        startForegroundService(intent)
    }

    private fun shareLog() {
        // The export reads, redacts and writes a file; that work
        // runs off the UI thread and only the chooser opens here,
        // so a slow disk cannot freeze the screen behind the tap.
        // Every step is guarded: a failed export, a missing or
        // empty file, a FileProvider refusal and a chooser with
        // no handler each end in a toast and a log line, never a
        // crash on the tap.
        val appContext = applicationContext
        Thread({
            val file = runCatching { LivingLog.exportFile(appContext) }
                .onFailure { error ->
                    LivingLog.log(
                        "APP", "share log export failed",
                        mapOf("error" to (error.message ?: error.javaClass.simpleName)),
                    )
                }
                .getOrNull()
            runOnUiThread {
                if (!alive()) return@runOnUiThread
                if (file == null || !file.isFile || file.length() <= 0L) {
                    LivingLog.log(
                        "APP", "share log refused, export file missing or empty",
                        mapOf("bytes" to (file?.length() ?: -1L).toString()),
                    )
                    toast("Failed.")
                    return@runOnUiThread
                }
                val shared = runCatching {
                    val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        // The clip carries the grant through the
                        // chooser to the app the user picks; the
                        // flag alone does not always survive it.
                        clipData = ClipData.newRawUri("", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, L10n.t("Share log")))
                }
                shared.onFailure { error ->
                    LivingLog.log(
                        "APP", "share log chooser failed",
                        mapOf("error" to (error.message ?: error.javaClass.simpleName)),
                    )
                    if (alive()) toast("Failed.")
                }
            }
        }, "wayout-share-log").start()
    }
    companion object {
        // The displayed connecting percent survives activity
        // recreation (rotation, theme and language switches)
        // with the engine session it describes. Engine's phase
        // floor is the truth; this is only the creep above it,
        // and it resets when the gauge leaves connecting.
        private var preservedConnectShown: Float = 0f
        // Main-screen transient decor survives recreation too:
        // the optimistic press paint and the ping tween resume
        // where they stood instead of snapping back.
        private var optimisticPhase: Engine.Phase? = null
        private var optimisticAtMs: Long = 0L
        private var optimisticFrom: Engine.Phase? = null
        // The power intent generation this paint claimed, and
        // the engine session generation standing at the press.
        // A newer claim from tile, notification or system
        // supersedes the paint; the session generation tells
        // a new session's live phase from the old session
        // still tearing down behind a reversal.
        private var optimisticPowerGen: Int = 0
        private var optimisticEngineGen: Int = 0
        private var pendingPermissionPowerGen: Int = 0
        private var pingShown: Long = -1
        private var pingTarget: Long = -1

        // Process-global overlay preservation, the same road as
        // the connecting percent above and the speed run in
        // SpeedTest: it lives with the engine session, survives
        // activity recreation, and dies with the process.
        private enum class OverlayKind {
            SHARE, ABOUT, DONATION, FIRST_RUN, UPDATE, ANNOUNCEMENT, SETTINGS,
            COUNTRY, ADD_SUBSCRIPTION, HISTORY, SPEED, CLEANNESS,
            ALWAYS_ON,
        }

        private data class PreservedSettings(
            val language: String,
            val routingEnabled: Boolean,
            val bypassLan: Boolean,
            val vpnMode: Boolean,
            val killSwitch: Boolean,
            val lanSharing: Boolean,
            val lanAuth: Boolean,
            val lanUsername: String,
            val lanPassword: String,
            val lanPort: String,
            val theme: DesignTokens.ThemeMode,
            val pureBlack: Boolean,
            val accent: DesignTokens.Accent,
            val geoSource: String,
            val manualBypass: String,
            val perAppEnabled: Boolean,
            val perAppBypass: Boolean,
            val perAppSet: Set<String>,
            val appSearchQuery: String,
            val gpsEnabled: Boolean,
            val subpage: String?,
            val scrollY: Int,
            val openSection: String?,
            val armedShareSnapshot: String?,
        )

        private data class PreservedCountry(
            val scrollY: Int,
            val savedExpanded: Boolean,
            val subscriptionsExpanded: Boolean,
            val lastRemovedSaved: SavedExits.Saved?,
            val armedRemoveId: String?,
            // The one open subscription detail and how many of
            // its config rows stand rendered, across rotation.
            val openSubscriptionId: String? = null,
            val openSubscriptionShown: Int = 200,
            // The WARP only explanation and protocol rows
            // stand open across rotation, like Saved.
            val warpExpanded: Boolean = false,
            // Undoing a removal restores the standing exact
            // selection too when the removed row was it.
            val lastRemovedWasExactSaved: Boolean = false,
        )

        private data class PreservedAddSubscription(
            val text: String,
            val selectionStart: Int,
            val selectionEnd: Int,
        )

        private data class PreservedCleanness(
            val scrollY: Int,
            val checking: Boolean,
            val polledIp: String,
        )

        private val preservedOverlayStack = ArrayList<OverlayKind>()
        private var preservedSettings: PreservedSettings? = null
        private var preservedCountry: PreservedCountry? = null
        private var preservedAddSubscription: PreservedAddSubscription? = null
        private var preservedHistoryScrollY: Int? = null
        private var preservedHistoryPinned: Boolean? = null
        private var preservedCleanness: PreservedCleanness? = null
        // Connections tab, filters and expanded groups, and
        // the banner dismissal, survive recreation for the
        // session instead of resetting under the user.
        private var preservedConnectionsTab: Int = 0
        private var preservedConnectionsFilter: Int = 0
        private var preservedConnectionsTcp: Boolean = true
        private var preservedConnectionsUdp: Boolean = true
        private val preservedConnectionsExpanded = HashSet<Int>()
        private var preservedConnectionsSeeded: Boolean = false
        private var preservedNotifDismissed: Boolean = false
        private var preservedNotifDismissedPowerGen: Int = -1
        private var preservedUpdateInfo: UpdateInfo? = null
        private var preservedAnnouncement: Announcement? = null
        // The preserved announcement's dismiss delay still
        // standing, in milliseconds of visible time. It rides
        // beside preservedAnnouncement through recreation, so
        // rotation resumes the countdown where it stood and
        // never resets or extends it; a real dismissal, a
        // failed open and a non-recreation destroy clear it
        // with the announcement itself.
        private var preservedAnnouncementDismissRemainingMs: Long? = null
        // The blocking action announcement standing eligible
        // and unresolved, if any: power reads it, the update
        // offer waits behind it, and the offer road shows it
        // before a connection. Recomputed from the persisted
        // cache at launch, after every fetch and after every
        // resolution, so it never trusts a stale standing.
        private var pendingBlockingAnnouncement: Announcement? = null
        // The donation dialogue stands open from a blocking
        // announcement's Support button: power stays blocked
        // until it closes, across recreation.
        private var donationFromAnnouncementOpen = false
        // Support was tapped and the announcement is closing
        // toward the donation dialogue: rides recreation so
        // rotation inside the closing motion lands in the
        // donation dialogue, never back on the announcement.
        private var preservedAnnouncementSupportChosen = false
        private var announcementChecking = false
        private var updateChecking = false
        private var updateStatus: String? = null
        // Update session state, process-global like
        // updateChecking so recreation neither duplicates
        // the launch check nor loses its one connected
        // retry or a pending dialogue offer. A session ends
        // when the activity is destroyed for good, not on
        // recreation: onDestroy resets the started and spent
        // flags there, while an armed retry and a pending
        // offer carry into the next open as earned facts.
        private var updateAutoCheckStarted = false
        private var updateRetryArmed = false
        private var updateRetrySpent = false
        private var updateRetryScheduled = false
        private var pendingUpdateOffer: UpdateInfo? = null
        private val preservedScrollY = HashMap<OverlayKind, Int>()

        private fun clearPreservedOverlay(kind: OverlayKind) {
            when (kind) {
                OverlayKind.SETTINGS -> preservedSettings = null
                OverlayKind.COUNTRY -> preservedCountry = null
                OverlayKind.ADD_SUBSCRIPTION -> preservedAddSubscription = null
                OverlayKind.HISTORY -> {
                    preservedHistoryScrollY = null
                    preservedHistoryPinned = null
                }
                OverlayKind.CLEANNESS -> preservedCleanness = null
                OverlayKind.UPDATE -> preservedUpdateInfo = null
                OverlayKind.ANNOUNCEMENT -> {
                    preservedAnnouncement = null
                    preservedAnnouncementDismissRemainingMs = null
                }
                else -> Unit
            }
            preservedScrollY.remove(kind)
        }
    }

}
