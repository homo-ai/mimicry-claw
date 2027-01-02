using Avalonia;
using Avalonia.Controls;
using Avalonia.Media;
using Mimicry.Gui.Glass.Geometry;
using Mimicry.Gui.Glass.Rendering;

namespace Mimicry.Gui.Glass;

/// <summary>
/// A container with a Liquid Glass material background. Child controls stay normal
/// Avalonia controls drawn on top, so text selection, IME and accessibility work.
///
/// <para>Layered material:</para>
/// <list type="number">
/// <item><description>Base tint + edge border so the glass reads as a physical surface even over flat backgrounds or on non-GPU machines.</description></item>
/// <item><description>Optional optical pass (refraction/dispersion/Fresnel shader) when a real GPU context is present.</description></item>
/// </list>
/// </summary>
public class GlassPanel : Decorator
{
    public static readonly StyledProperty<LiquidGlassPreset> PresetProperty =
        AvaloniaProperty.Register<GlassPanel, LiquidGlassPreset>(nameof(Preset), LiquidGlassPreset.Clear);

    public static readonly StyledProperty<double> CornerRadiusProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(CornerRadius), 14.0);

    public static readonly StyledProperty<double> SmoothingProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(Smoothing), 1.0);

    public static readonly StyledProperty<Color> TintProperty =
        AvaloniaProperty.Register<GlassPanel, Color>(nameof(Tint), Color.FromArgb(0, 255, 255, 255));

    public static readonly StyledProperty<double> DispersionProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(Dispersion), 7.0);

    public static readonly StyledProperty<double> RefractionProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(Refraction), 0.05);

    public static readonly StyledProperty<double> IndexOfRefractionProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(IndexOfRefraction), 1.40);

    public static readonly StyledProperty<double> BlurRadiusProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(BlurRadius), 1.0);

    public static readonly StyledProperty<double> FresnelIntensityProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(FresnelIntensity), 0.20);

    public static readonly StyledProperty<bool> OpticsEnabledProperty =
        AvaloniaProperty.Register<GlassPanel, bool>(nameof(OpticsEnabled), true);

    public static readonly StyledProperty<double> StrengthProperty =
        AvaloniaProperty.Register<GlassPanel, double>(nameof(Strength), 0.1);
    public double Strength { get => GetValue(StrengthProperty); set => SetValue(StrengthProperty, value); }

    public GlassPanel() => ActualThemeVariantChanged += (_, _) => InvalidateVisual();

    static GlassPanel()
    {
        AffectsRender<GlassPanel>(
            PresetProperty, CornerRadiusProperty, SmoothingProperty, TintProperty,
            DispersionProperty, RefractionProperty, IndexOfRefractionProperty,
            BlurRadiusProperty, FresnelIntensityProperty, OpticsEnabledProperty, StrengthProperty);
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
        if (size.Width < 2 || size.Height < 2) return;

        double radius = Math.Clamp(CornerRadius, 0, Math.Min(size.Width, size.Height) / 2.0);
        var shape = new RectangleGeometry(new Rect(size), radius, radius);

        // 1) Base material body: translucent smoked glass so content is readable AND the
        //    surface visibly separates from the background. Solid fallback mode (reduce
        //    transparency / manual) uses near-opaque.
        if (!OpticsEnabled)
        {
            context.DrawGeometry(new SolidColorBrush(Color.FromArgb(245, 20, 21, 29)), new Pen(new SolidColorBrush(Color.FromArgb(60, 167, 139, 250)), 1), shape);
            return;
        }

        byte tone = ActualThemeVariant == Avalonia.Styling.ThemeVariant.Light ? (byte)255 : (byte)32;
        Color overlayColor = Color.FromArgb((byte)(8 + Strength * 180), tone, tone, tone);

        // Drop shadow under the floating surface (drawn first; it sits outside the glass
        // silhouette except for a few pixels, and the shader captures with a small margin).
        context.DrawGeometry(new SolidColorBrush(Color.FromArgb(45, 0, 0, 0)), null, new RectangleGeometry(new Rect(0, 4, size.Width, size.Height), radius, radius));

        // 1) Glass optics pass (samples ambient backdrop, never itself).
        LiquidGlassRenderParams parameters = LiquidGlassRenderParams.ForPreset(Preset) with
        {
            Tint = Tint,
            Dispersion = (float)Math.Max(0, Dispersion),
            RefractionDistance = (float)Math.Max(0, Refraction),
            IndexOfRefraction = (float)Math.Max(1.0, IndexOfRefraction),
            BlurRadius = (float)(BlurRadius + Strength * 14),
            FresnelIntensity = (float)Math.Max(0, FresnelIntensity),
        };

        var descriptor = LiquidGlassShapeDescriptor.Create(size.Width / 2.0, size.Height / 2.0, size.Width, size.Height, radius, Smoothing);
        var contour = ContinuousCornerMath.BuildRectangleContour(size.Width, size.Height, radius, Smoothing);

        context.Custom(new LiquidGlassDrawOperation(
            new Rect(size),
            new[] { descriptor },
            1,
            0f,
            0,
            contour,
            parameters));

        // 2) Translucent tint veil ON TOP of glass for legibility (does not affect sampling).
        context.DrawGeometry(new SolidColorBrush(overlayColor), null, shape);

        // 3) Specular rim highlight: top-left bright, bottom-right subtle (gives the glass edge).
        var rim = new LinearGradientBrush
        {
            StartPoint = new RelativePoint(0, 0, RelativeUnit.Relative),
            EndPoint = new RelativePoint(1, 1, RelativeUnit.Relative),
        };
        rim.GradientStops.Add(new GradientStop(Color.FromArgb(120, 255, 255, 255), 0));
        rim.GradientStops.Add(new GradientStop(Color.FromArgb(28, 167, 139, 250), 0.45));
        rim.GradientStops.Add(new GradientStop(Color.FromArgb(85, 255, 255, 255), 1));
        context.DrawGeometry(null, new Pen(rim, 1.2), shape);
    }
}
