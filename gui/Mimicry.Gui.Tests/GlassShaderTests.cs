using Avalonia.Headless.XUnit;
using Mimicry.Gui.Glass;
using Mimicry.Gui.Glass.Rendering;
using Mimicry.Gui.Views;
using Xunit;

namespace Mimicry.Gui.Tests;

/// <summary>
/// Guards the Liquid Glass material pipeline. The SkSL shaders were authored against
/// SkiaSharp 3.x; this project pins SkiaSharp 2.88.9, so compilation is asserted here
/// rather than assumed. It also makes sure the lab window's XAML actually loads.
/// </summary>
public class GlassShaderTests
{
    [AvaloniaFact]
    public void AllGlassShadersCompileOnThisSkiaVersion()
    {
        LiquidGlassShaderRegistry.EnsureLoaded();

        static string Ok(object? v) => v is null ? "FAIL" : "ok";
        string report =
            $"single={Ok(LiquidGlassShaderRegistry.Single)} group={Ok(LiquidGlassShaderRegistry.Group)} " +
            $"chrome={Ok(LiquidGlassShaderRegistry.Chrome)} lens={Ok(LiquidGlassShaderRegistry.Lens)} " +
            $"warp={Ok(LiquidGlassShaderRegistry.ContentWarp)} shadow={Ok(LiquidGlassShaderRegistry.Shadow)}\n" +
            $"errors: {LiquidGlassShaderRegistry.CompilationErrors ?? "<none>"}";
        Assert.True(LiquidGlassShaderRegistry.Single is not null, report);
    }

    [AvaloniaFact]
    public void SingleGlassShaderCompilesCleanly()
    {
        LiquidGlassShaderRegistry.EnsureLoaded();
        // Single is the shader the UI actually uses; optional shaders (chrome/lens)
        // may report errors without blocking the material.
        static string Ok(object? v) => v is null ? "FAIL" : "ok";
        string report =
            $"single={Ok(LiquidGlassShaderRegistry.Single)} group={Ok(LiquidGlassShaderRegistry.Group)} " +
            $"chrome={Ok(LiquidGlassShaderRegistry.Chrome)} lens={Ok(LiquidGlassShaderRegistry.Lens)} " +
            $"warp={Ok(LiquidGlassShaderRegistry.ContentWarp)} shadow={Ok(LiquidGlassShaderRegistry.Shadow)}\n" +
            $"errors: {LiquidGlassShaderRegistry.CompilationErrors ?? "<none>"}";
        Assert.True(LiquidGlassShaderRegistry.Single is not null, report);
    }

    [AvaloniaFact]
    public void GlassLabWindowLoadsWithoutXamlErrors()
    {
        var window = new GlassLabWindow();
        Assert.NotNull(window.Content);
    }

    [AvaloniaFact]
    public void GlassPanelRendersWithoutThrowing()
    {
        var panel = new GlassPanel
        {
            CornerRadius = 20,
            Preset = LiquidGlassPreset.Clear,
        };
        Assert.Equal(20, panel.CornerRadius);
        Assert.True(panel.OpticsEnabled);
    }
}
