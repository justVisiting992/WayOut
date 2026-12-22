// SPDX-License-Identifier: AGPL-3.0-only
// Donation entries behind the About donation card, copied
// from Android Donations.kt and DonationCardView.kt. The card
// and its floating dialogue stand in the exact Android
// geometry at tablet scale. Never invent an address, a coin
// or a network here, and never copy one from anywhere else:
// a wrong address quietly sends a supporter's money to a
// stranger. Each entry Arman supplies is one line below and
// the dialogue lists it with its coin, network, copyable
// address and copy button only, no QR codes (user order
// 2026-12-21), no other code change needed.
namespace WayOut.App;

/// <summary>One crypto donation destination: the coin, the
/// network it must be sent on, and the address itself. Coin
/// and network show exactly as written here, never
/// translated: they are the names a wallet shows, and a
/// translated network name is how money gets sent to the
/// wrong chain.</summary>
public sealed record DonationEntry(
    string Coin, string Network, string Address);

public static class Donations
{
    // Supplied by Arman 2026-12-21, Android Donations.kt
    // exact. Checksums verified: TRON Base58Check, BEP20
    // EIP-55 casing, and TON friendly-address CRC16. Keep
    // every character exact.
    public static readonly IReadOnlyList<DonationEntry> Entries =
        new[]
        {
            new DonationEntry(
                "USDT", "TRC20",
                "TM1af8sE86r61wqwpuicD46EK622FWDnut"),
            new DonationEntry(
                "USDT", "BEP20",
                "0xfbd156D521455C7438BB13112dDaEF7dD172a3e2"),
            // Native coin of the TON network, renamed
            // GRAM: both names stand so donors recognise
            // it either way (user order 2026-12-21).
            new DonationEntry(
                "TON (GRAM)", "TON",
                "UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5"),
        };

    /// <summary>The entries the dialogue may show: trimmed,
    /// and only whole ones, Android validEntries exact. A
    /// half-filled line (coin without address, address
    /// without network, an address with whitespace in it)
    /// never renders, because a donation row missing its
    /// network is a way to lose money, not a way to give
    /// it.</summary>
    public static IReadOnlyList<DonationEntry> ValidEntries(
        IEnumerable<DonationEntry>? raw = null) =>
        (raw ?? Entries)
            .Select(entry => new DonationEntry(
                (entry.Coin ?? "").Trim(),
                (entry.Network ?? "").Trim(),
                (entry.Address ?? "").Trim()))
            .Where(entry => entry.Coin.Length > 0 &&
                entry.Network.Length > 0 &&
                entry.Address.Length > 0 &&
                !entry.Address.Any(char.IsWhiteSpace))
            .ToList();

    /// <summary>What the copy button puts on the clipboard:
    /// the address alone, exactly as listed.</summary>
    public static string CopyText(DonationEntry entry) =>
        (entry.Address ?? "").Trim();


    /// <summary>The card glow runs only while the About panel
    /// is the surface on screen: window shown, not minimized,
    /// About open, no donation dialogue covering it, and the
    /// system animation setting on. Every other state freezes
    /// the flow where it stands, so the glow never burns
    /// battery in the tray, behind a dialogue, or against
    /// reduced motion, Android DonationCardView gate adapted
    /// to the Windows panel roads.</summary>
    public static bool ShouldAnimate(
        bool windowVisible, bool minimized, bool aboutVisible,
        bool donationOpen, bool reducedMotion) =>
        windowVisible && !minimized && aboutVisible &&
        !donationOpen && !reducedMotion;
}

/// <summary>The donation card gradient, Android
/// DonationCardView companion exact: primary into secondary
/// into tertiary and back, so the mirrored flow is seamless.
/// Primary, secondary and tertiary always share one lightness
/// band, bright with near-black onPrimary in dark themes, mid
/// with white onPrimary in light ones. Light text means a
/// light theme, whose mid-tone stops deepen 28 percent toward
/// black, because raw Daylight emerald under white text is
/// only 3.8:1; deepened, the worst point of the whole flow,
/// glow spot included, stays at or above 4.9:1 for the
/// onPrimary text and heart. Dark text means the stops are
/// already bright and stand as the palette made them.</summary>
public static class DonationGlow
{
    /// <summary>One full flow loop, Android FLOW_MS. Slow on
    /// purpose: glow, not a screensaver.</summary>
    public const double FlowSeconds = 20;

    /// <summary>Flow position the card starts and parks at,
    /// mid-mix, so a static card still shows all three
    /// hues.</summary>
    public const double StartPhase = 0.18;

    // RGB triples, not WPF colors: the stop math stays pure
    // and testable off the UI assembly, the window converts
    // its palette roles in and the stops back out.
    public static (byte R, byte G, byte B)[] Stops(
        (byte R, byte G, byte B) primary,
        (byte R, byte G, byte B) secondary,
        (byte R, byte G, byte B) tertiary,
        (byte R, byte G, byte B) onPrimary)
    {
        var roles = new[] { primary, secondary, tertiary };
        var adjusted = Luminance(onPrimary) > 0.35
            ? roles.Select(role => Deepen(role, 0.28)).ToArray()
            : roles;
        return new[]
        {
            adjusted[0], adjusted[1], adjusted[2],
            adjusted[1], adjusted[0],
        };
    }

    /// <summary>Glow spot drift on the flow phase, Android
    /// sin(phase * 2 * PI): the two spots drift against each
    /// other on the same phase.</summary>
    public static double Drift(double phase) =>
        Math.Sin(phase * 2 * Math.PI);

    /// <summary>WCAG relative luminance, the contrast
    /// yardstick.</summary>
    public static double Luminance(
        (byte R, byte G, byte B) color)
    {
        static double Channel(byte value)
        {
            var c = value / 255.0;
            return c <= 0.03928
                ? c / 12.92
                : Math.Pow((c + 0.055) / 1.055, 2.4);
        }
        return 0.2126 * Channel(color.R) +
            0.7152 * Channel(color.G) +
            0.0722 * Channel(color.B);
    }

    private static (byte R, byte G, byte B) Deepen(
        (byte R, byte G, byte B) color, double amount) =>
        ((byte)Math.Round(color.R * (1 - amount)),
         (byte)Math.Round(color.G * (1 - amount)),
         (byte)Math.Round(color.B * (1 - amount)));
}
