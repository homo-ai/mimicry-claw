using System;
using Avalonia.Controls;
using Avalonia.Markup.Xaml;
using Avalonia.Media;
using Avalonia.Threading;
using Mimicry.Gui.Glass;
using Mimicry.Gui.Glass.Rendering;

namespace Mimicry.Gui.Views;

/// <summary>
/// Standalone laboratory for the Liquid Glass material. Three glass surfaces float over a
/// moving, high-contrast background and every optical parameter can be changed live, so the
/// material can be judged in real rendering instead of from a mockup.
/// </summary>
public partial class GlassLabWindow : Window
{
    private readonly DispatcherTimer _timer;
    private double _t;

    private GlassPanel? _sidebar;
    private GlassPanel? _card;
    private Slider? _tint;
    private Slider? _dispersion;
    private Slider? _refraction;
    private Slider? _ior;
    private Slider? _fresnel;
    private Slider? _radius;
    private CheckBox? _optics;
    private TextBlock? _diag;

    private double _blobAx, _blobAy, _blobBx, _blobBy, _blobCx, _blobCy;

    public GlassLabWindow()
    {
        AvaloniaXamlLoader.Load(this);

        _sidebar = this.FindControl<GlassPanel>("SidebarPanel");
        _card = this.FindControl<GlassPanel>("CardPanel");
        _tint = this.FindControl<Slider>("TintSlider");
        _dispersion = this.FindControl<Slider>("DispersionSlider");
        _refraction = this.FindControl<Slider>("RefractionSlider");
        _ior = this.FindControl<Slider>("IorSlider");
        _fresnel = this.FindControl<Slider>("FresnelSlider");
        _radius = this.FindControl<Slider>("RadiusSlider");
        _optics = this.FindControl<CheckBox>("OpticsToggle");
        _diag = this.FindControl<TextBlock>("DiagText");

        var canvas = this.FindControl<Canvas>("BackdropCanvas");
        if (canvas is not null)
        {
            var a = this.FindControl<Avalonia.Controls.Shapes.Ellipse>("BlobA");
            var b = this.FindControl<Avalonia.Controls.Shapes.Ellipse>("BlobB");
            var c = this.FindControl<Avalonia.Controls.Shapes.Ellipse>("BlobC");
            if (a is not null) { _blobAx = Canvas.GetLeft(a); _blobAy = Canvas.GetTop(a); }
            if (b is not null) { _blobBx = Canvas.GetLeft(b); _blobBy = Canvas.GetTop(b); }
            if (c is not null) { _blobCx = Canvas.GetLeft(c); _blobCy = Canvas.GetTop(c); }
        }

        WireControls();

        _timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(16) };
        _timer.Tick += (_, _) => Tick();
        _timer.Start();

        Closed += (_, _) => _timer.Stop();
    }

    private void WireControls()
    {
        if (_tint is not null) _tint.PropertyChanged += (_, e) => { if (e.Property == Slider.ValueProperty) Apply(); };
        if (_dispersion is not null) _dispersion.PropertyChanged += (_, e) => { if (e.Property == Slider.ValueProperty) Apply(); };
        if (_refraction is not null) _refraction.PropertyChanged += (_, e) => { if (e.Property == Slider.ValueProperty) Apply(); };
        if (_ior is not null) _ior.PropertyChanged += (_, e) => { if (e.Property == Slider.ValueProperty) Apply(); };
        if (_fresnel is not null) _fresnel.PropertyChanged += (_, e) => { if (e.Property == Slider.ValueProperty) Apply(); };
        if (_radius is not null) _radius.PropertyChanged += (_, e) => { if (e.Property == Slider.ValueProperty) Apply(); };
        if (_optics is not null) _optics.PropertyChanged += (_, e) => { if (e.Property == CheckBox.IsCheckedProperty) Apply(); };
        Apply();
    }

    private void Apply()
    {
        byte alpha = (byte)Math.Clamp(_tint?.Value ?? 0, 0, 255);
        foreach (GlassPanel? panel in new[] { _sidebar, _card })
        {
            if (panel is null) continue;
            panel.Tint = Color.FromArgb(alpha, 255, 255, 255);
            panel.Dispersion = _dispersion?.Value ?? 7;
            panel.Refraction = _refraction?.Value ?? 0.05;
            panel.IndexOfRefraction = _ior?.Value ?? 1.40;
            panel.FresnelIntensity = _fresnel?.Value ?? 0.20;
            panel.CornerRadius = _radius?.Value ?? 26;
            panel.OpticsEnabled = _optics?.IsChecked ?? true;
        }
    }

    private void Tick()
    {
        _t += 0.016;

        Move("BlobA", _blobAx + 70 * Math.Sin(_t * 0.6), _blobAy + 50 * Math.Cos(_t * 0.45));
        Move("BlobB", _blobBx + 90 * Math.Cos(_t * 0.35), _blobBy + 60 * Math.Sin(_t * 0.5));
        Move("BlobC", _blobCx + 80 * Math.Sin(_t * 0.5 + 2), _blobCy + 70 * Math.Cos(_t * 0.4 + 1));

        UpdateDiagnostics();
    }

    private void Move(string name, double left, double top)
    {
        var shape = this.FindControl<Avalonia.Controls.Shapes.Ellipse>(name);
        if (shape is null) return;
        Canvas.SetLeft(shape, left);
        Canvas.SetTop(shape, top);
    }

    private void UpdateDiagnostics()
    {
        if (_diag is null) return;
        var snap = LiquidGlassDiagnostics.Snapshot;
        string errors = LiquidGlassShaderRegistry.CompilationErrors ?? "none";
        _diag.Text =
            $"draws={snap.GlassDraws} gpu={snap.GpuSnapshots} cpu={snap.CpuSnapshots}\n" +
            $"total={snap.LastTotalRenderMs:F2}ms snap={snap.LastSnapshotMs:F2}ms comp={snap.LastCompositeMs:F2}ms\n" +
            $"shader errors: {errors}";
    }
}
