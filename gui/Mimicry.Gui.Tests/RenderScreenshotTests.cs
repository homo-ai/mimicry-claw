using System.IO;
using Avalonia;
using Avalonia.Controls;
using Avalonia.Headless;
using Avalonia.Headless.XUnit;
using Avalonia.Media.Imaging;
using Avalonia.Platform;
using Avalonia.Threading;
using Mimicry.Gui.ViewModels;
using Mimicry.Gui.Views;
using Xunit;

namespace Mimicry.Gui.Tests;

/// <summary>
/// Renders the real main window XAML to a PNG file so visual layout can be inspected
/// directly (headless Skia software renderer). Writes to ./screenshots/.
/// </summary>
public class RenderScreenshotTests
{
    [AvaloniaFact]
    public void CaptureMainWindowToPng()
    {
        var outDir = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", "..", "..", "screenshots"));
        Directory.CreateDirectory(outDir);

        var vm = new MainViewModel();
        vm.ApplyEvent(Event(1, """
            {"type":"message","taskId":"t1","messageId":"m1","role":"user","text":"修复 Runtime 初始化问题，并运行测试","streaming":false}
            """));
        vm.ApplyEvent(Event(2, """
            {"type":"message","taskId":"t1","messageId":"m2","role":"assistant","text":"我先检查初始化流程，再执行修复并验证结果。","streaming":false}
            """));
        vm.ActivateSession("s1");

        var window = new MainWindow
        {
            DataContext = vm,
            Width = 1440,
            Height = 900,
        };
        window.Show();
        Dispatcher.UIThread.RunJobs();

        // Note: custom-drawn glass requires a Skia surface; in headless mode the
        // ambient canvas + fallback tint still render, letting us judge layout.
        var bitmap = new RenderTargetBitmap(new PixelSize(1440, 900), new Vector(96, 96));
        bitmap.Render(window);
        using (var fs = File.Create(Path.Combine(outDir, "main-work.png"))) bitmap.Save(fs);

        // Also capture Settings (custom provider form)
        vm.NavigateCommand.Execute("Settings");
        Dispatcher.UIThread.RunJobs();
        var bitmap2 = new RenderTargetBitmap(new PixelSize(1440, 900), new Vector(96, 96));
        bitmap2.Render(window);
        using (var fs = File.Create(Path.Combine(outDir, "settings.png"))) bitmap2.Save(fs);

        window.Close();
        vm.Dispose();

        Assert.True(File.Exists(Path.Combine(outDir, "main-work.png")));
    }

    private static Mimicry.Gui.Models.EventEnvelope Event(long seq, string json) => new()
    {
        Seq = seq,
        Timestamp = 1700000000000L + seq,
        Event = System.Text.Json.JsonDocument.Parse(json).RootElement.Clone(),
    };
}
