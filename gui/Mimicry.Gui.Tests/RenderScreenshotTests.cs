using System;
using System.IO;
using Avalonia;
using Avalonia.Headless;
using Avalonia.Headless.XUnit;
using Avalonia.Media.Imaging;
using Avalonia.Threading;
using Mimicry.Gui.ViewModels;
using Mimicry.Gui.Views;
using Xunit;

namespace Mimicry.Gui.Tests;

/// <summary>
/// Captures real rendered frames of the main window via the Avalonia headless
/// platform so visual layout can be reviewed from CI without a display.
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

        SaveFrame(window, Path.Combine(outDir, "main-work.png"));

        vm.NavigateCommand.Execute("Settings");
        Dispatcher.UIThread.RunJobs();
        SaveFrame(window, Path.Combine(outDir, "settings.png"));

        window.Close();
        vm.Dispose();

        Assert.True(new FileInfo(Path.Combine(outDir, "main-work.png")).Length > 1000, "screenshot must not be empty");
    }

    private static void SaveFrame(Avalonia.Controls.Window window, string path)
    {
        using var frame = window.CaptureRenderedFrame();
        if (frame is null) throw new InvalidOperationException("Headless renderer returned no frame.");
        using var stream = File.Create(path);
        frame.Save(stream, 100);
    }

    private static Mimicry.Gui.Models.EventEnvelope Event(long seq, string json) => new()
    {
        Seq = seq,
        Timestamp = 1700000000000L + seq,
        Event = System.Text.Json.JsonDocument.Parse(json).RootElement.Clone(),
    };
}
