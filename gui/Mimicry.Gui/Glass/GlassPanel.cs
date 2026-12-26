using Avalonia;
using Avalonia.Controls;
using Avalonia.Media;
using Mimicry.Gui.Glass.Geometry;
using Mimicry.Gui.Glass.Rendering;

namespace Mimicry.Gui.Glass;

/// <summary>
/// A container whose background is real Liquid Glass: it samples the pixels already
/// rendered beneath it and runs a physical optics shader (Snell refraction, RGB
/// dispersion, Fresnel rim, directional glare).
///
/// <para>
/// Content placed inside (TextBlock, TextBox, ...) stays a normal Avalonia control and
/// is drawn on top of the glass, so text selection, Chinese IME input and accessibility
/// keep working. Only the material is custom-drawn.
/// </para>
///
/// <para>
/// The glass layer is drawn by a custom draw operation that never participates in hit
/// testing, so input always reaches the real controls above it.
/// </para>
/// </summary>
public class GlassPanel : Decorator
{
    public static readonly StyledProperty<LiquidGlassPreset> PresetProperty =
        AvaloniaProperty.Register<GlassPanel, LiquidGlassPreset>(nameof(Preset), LiquidGlassPreset.Clear);

    /// <summary>Corner radius in DIPs.</summary>
    public static readonly StyledProperty<double> CornerRadiusProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(CornerRadius), 16.0);

    /// <summary>G² continuous-corner smoothing (0 = circular arc, 1 = full Apple smoothing).</summary>
    public static readonly StyledProperty<double> SmoothingProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(Smoothing), 1.0);

    /// <summary>Tint overlay. Alpha 0 keeps the glass fully transparent (crystal look).</summary>
    public static readonly StyledProperty<Color> TintProperty =
        AvaloniaProperty.Register<GlassPanel, Color>(nameof(Tint), Color.FromArgb(0, 255, 255, 255));

    /// <summary>Chromatic dispersion gain; higher values spread RGB at the rim.</summary>
    public static readonly StyledProperty<double> DispersionProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(Dispersion), 7.0);

    /// <summary>Refraction distance (studio scale). 0.05 matches the Clear preset.</summary>
    public static readonly StyledProperty<double> RefractionProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(Refraction), 0.05);

    /// <summary>Index of refraction (1.0 = none, 1.40 = glass).</summary>
    public static readonly StyledProperty<double> IndexOfRefractionProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(IndexOfRefraction), 1.40);

    /// <summary>Backdrop blur in DIPs. The Clear preset uses ~1 (visually sharp).</summary>
    public static readonly StyledProperty<double> BlurRadiusProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(BlurRadius), 1.0);

    /// <summary>Fresnel rim highlight intensity.</summary>
    public static readonly StyledProperty<double> FresnelIntensityProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(FresnelIntensity), 0.20);

    /// <summary>When false, skips the optics shader and paints a translucent fallback.</summary>
    public static readonly StyledProperty<bool> OpticsEnabledProperty =
        AvaloniaProperty.Register<GlassPanel, bool>(nameof(OpticsEnabled), true);

    static GlassPanel()
    {
        AffectsRender<GlassPanel>(
            PresetProperty, CornerRadiusProperty, SmoothingProperty, TintProperty,
            DispersionProperty, RefractionProperty, IndexOfRefractionProperty,
            BlurRadiusProperty, FresnelIntensityProperty, OpticsEnabledProperty);
    }

    public LiquidGlassPreset Preset { get => GetValue(PresetProperty); set => SetValue(PresetProperty, value); }
    public double CornerRadius { get => GetValue(CornerRadiusProperty); set => SetValue(CornerRadiusProperty, value); }
    public double Smoothing { get => GetValue(SmoothingProperty); set => SetValue(SmoothingProperty, value); }
    public Color Tint { get => GetValue(TintProperty); set => SetValue(TintProperty, value); }
    public double Dispersion { get => GetValue(DispersionProperty); set => SetValue(DispersionProperty, value); }
    public double Refraction { get => GetValue(RefractionProperty); set => SetValue(RefractionProperty, value); }
    public double IndexOfRefraction { get => GetValue(IndexOfRefractionProperty); set => SetValue(IndexOfRefractionProperty, value); }
    public double BlurRadius { get => GetValue(BlurRadiusProperty); set => SetValue(BlurRadiusProperty, value); }
    public double FresnelIntensity { get => GetValue(FresnelIntensityProperty); set => SetValue(FresnelIntensityProperty, value); }
    public bool OpticsEnabled { get => GetValue(OpticsEnabledProperty); set => SetValue(OpticsEnabledProperty, value); }

    public override void Render(DrawingContext context)
    {
        Size size = Bounds.Size;
        if (size.Width < 2 || size.Height < 2)
            return;

        double radius = Math.Clamp(CornerRadius, 0, Math.Min(size.Width, size.Height) / 2.0);
        var fallbackGeometry = new RectangleGeometry(new Rect(size), radius, radius);

        if (!OpticsEnabled)
        {
            // Explicit solid-ish fallback: used for reduce-transparency, software
            // rendering and remote desktop, where sampling would be wrong or unsafe.
            var fallback = new SolidColorBrush(Color.FromArgb(235, 24, 24, 32));
            context.DrawGeometry(fallback, null, fallbackGeometry);
            return;
        }

        // Paint a faint tint first. If the optics pass cannot run (no Skia lease,
        // shader compile failure), the panel still reads as a surface instead of
        // vanishing and leaving unreadable text on the page background.
        if (Tint.A > 0)
        {
            context.DrawGeometry(new SolidColorBrush(Tint), null, fallbackGeometry);
        }
        else
        {
            context.DrawGeometry(new SolidColorBrush(Color.FromArgb(10, 255, 255, 255)), null, fallbackGeometry);
        }

        LiquidGlassRenderParams parameters = LiquidGlassRenderParams.ForPreset(Preset) with
        {
            Tint = Tint,
            Dispersion = (float)Math.Max(0, Dispersion),
            RefractionDistance = (float)Math.Max(0, Refraction),
            IndexOfRefraction = (float)Math.Max(1.0, IndexOfRefraction),
            BlurRadius = (float)Math.Max(0, BlurRadius),
            FresnelIntensity = (float)Math.Max(0, FresnelIntensity),
        };

        var shape = LiquidGlassShapeDescriptor.Create(
            size.Width / 2.0,
            size.Height / 2.0,
            size.Width,
            size.Height,
            radius,
            Smoothing);

        ContinuousCornerMath.ContourData contour =
            ContinuousCornerMath.BuildRectangleContour(size.Width, size.Height, radius, Smoothing);

        context.Custom(new LiquidGlassDrawOperation(
            new Rect(size),
            new[] { shape },
            1,
            0f,
            0,
            contour,
            parameters));
    }
}
