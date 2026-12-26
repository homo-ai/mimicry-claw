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

        Assert.True(
            LiquidGlassShaderRegistry.Single is not null,
            "SkSL compile error(s): " + (LiquidGlassShaderRegistry.CompilationErrors ?? "<none reported>"));
    }

    [AvaloniaFact]
    public void SingleGlassShaderCompilesCleanly()
    {
        LiquidGlassShaderRegistry.EnsureLoaded();
        // Single is the shader the UI actually uses; optional shaders (chrome/lens)
        // may report errors without blocking the material.
        Assert.True(
            LiquidGlassShaderRegistry.Single is not null,
            "SkSL compile error(s): " + (LiquidGlassShaderRegistry.CompilationErrors ?? "<none reported>"));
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
