using System;
using System.Windows;
using System.Windows.Media.Animation;
namespace WayOut.Spike;
public partial class MainWindow : Window
{
    private bool _fa = true;
    public MainWindow()
    {
        InitializeComponent();
        FlowDirection = FlowDirection.RightToLeft;
        // Gentler heartbeat: 2.6s cycle, equal gentle opening and closing,
        // the exact feel approved on Android. Composition thread only.
        var anim = new DoubleAnimation(1.0, 1.12, TimeSpan.FromSeconds(1.3))
        { AutoReverse = true, RepeatBehavior = RepeatBehavior.Forever,
          EasingFunction = new SineEase { EasingMode = EasingMode.EaseInOut } };
        RingScale.BeginAnimation(System.Windows.Media.ScaleTransform.ScaleXProperty, anim);
        RingScale.BeginAnimation(System.Windows.Media.ScaleTransform.ScaleYProperty, anim);
    }
    private void OnToggle(object sender, RoutedEventArgs e)
    {
        _fa = !_fa;
        FlowDirection = _fa ? FlowDirection.RightToLeft : FlowDirection.LeftToRight;
        Status.Text = _fa ? "متصل" : "Connected";
        Body.Text = _fa
            ? "این نمونه برای اثبات شکل‌دهی پارسی، راست‌چین شدن کامل و فونت وزیرمتن است."
            : "This spike proves Persian shaping, full RTL mirroring, and Vazirmatn.";
    }
}
