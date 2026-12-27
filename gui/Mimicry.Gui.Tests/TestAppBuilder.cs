using Avalonia;
using Avalonia.Headless;

namespace Mimicry.Gui.Tests;

/// <summary>
/// Headless Skia backend so real frames can be rendered in CI (software rasterizer).
/// </summary>
public static class TestAppBuilder
{
    public static AppBuilder BuildAvaloniaApp() =>
        AppBuilder.Configure<Mimicry.Gui.App>()
            .UseSkia()
            .WithInterFont()
            .UseHeadless(new AvaloniaHeadlessPlatformOptions
            {
                UseHeadlessDrawing = false,
                UseSkia = true,
            });
}
