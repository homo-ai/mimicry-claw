using Avalonia;
using Avalonia.Controls;
using Avalonia.Headless;
using Avalonia.Threading;
using Mimicry.Gui.ViewModels;
using Mimicry.Gui.Views;

namespace Mimicry.Gui.Shot;

public static class Program
{
    public static void Main(string[] args)
    {
    var outDir = args.Length > 0 ? args[0] : "screenshots";
    Directory.CreateDirectory(outDir);

    var builder = AppBuilder.Configure<Mimicry.Gui.App>()
        .UseHeadless(new AvaloniaHeadlessPlatformOptions { UseHeadlessDrawing = false })
        .UseSkia();
    builder.SetupWithoutStarting();

    static void Capture(Window w, string path)
    {
        using var frame = w.CaptureRenderedFrame();
        if (frame is null) { Console.WriteLine("no frame for " + path); return; }
        using var fs = File.Create(path);
        frame.Save(fs, 100);
        Console.WriteLine($"saved {path} ({new FileInfo(path).Length} bytes)");
    }


    var mainVm = new MainViewModel();
    var w = new MainWindow { DataContext = mainVm, Width = 1440, Height = 900 };
    w.Show();
    Dispatcher.UIThread.RunJobs();
    Capture(w, Path.Combine(outDir, "main-work.png"));

    mainVm.NavigateCommand.Execute("Settings");
    Dispatcher.UIThread.RunJobs();
    Capture(w, Path.Combine(outDir, "settings.png"));

    mainVm.NavigateCommand.Execute("Tool Activity");
    Dispatcher.UIThread.RunJobs();
    Capture(w, Path.Combine(outDir, "tools.png"));

    // Exit immediately to avoid Skia native teardown crashes in headless mode.
    Environment.Exit(0);
    }

    private static void Capture(Window w, string path)
    {
        using var frame = w.CaptureRenderedFrame();
        if (frame is null) { Console.WriteLine("no frame for " + path); return; }
        using var fs = File.Create(path);
        frame.Save(fs, 100);
        Console.WriteLine($"saved {path} ({new FileInfo(path).Length} bytes)");
    }
}
