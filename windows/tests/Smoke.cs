using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using ReelBridgeSetup;

internal static class Smoke
{
    [STAThread]
    public static void Main()
    {
        var draft = Convert.ToBase64String(System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(
            new[] { @"D:\电影", @"\\host\untrusted", "relative" }));
        var launch = SetupEngine.ReadLaunch(["tool", "--check", draft]);
        if (!launch.Diagnose || launch.Paths is not [@"D:\电影"] ||
            SetupEngine.ReadLaunch(["tool", "--review", draft]).Diagnose ||
            SetupEngine.ReadLaunch(["tool", "--save", draft]).Paths.Length != 0)
            throw new Exception("Unexpected behavior for elevated launch");
        Console.WriteLine("OK: read-only diagnostics request survives elevation arguments");
        if (!SetupEngine.IsAdmin())
        {
            Reply res = SetupEngine.Execute("load", "", []).GetAwaiter().GetResult();
            if (res.Ok || !res.Error.Contains("管理员")) throw new Exception("Missing permission guidance");
            Console.WriteLine("OK: embedded engine reports missing admin rights");
        }
        _ = new App();
        var window = new MainWindow();
        ((System.Collections.ObjectModel.ObservableCollection<Folder>)window.Folders.ItemsSource).Add(new Folder("电影", @"D:\电影"));
        ((System.Collections.ObjectModel.ObservableCollection<Folder>)window.Folders.ItemsSource).Add(new Folder("音乐", @"E:\音乐"));
        window.Empty.Visibility = Visibility.Collapsed;
        window.Addresses.Text = "192.168.1.10";
        window.Secret.Text = "••••••••••••••••";
        window.StatusTitle.Text = "目录设置完成";
        window.StatusDetail.Text = "请在电视上输入专用密码。";
        var root = (Grid)window.Content;
        root.Background = window.Background;
        root.Measure(new Size(932, 675));
        root.Arrange(new Rect(0, 0, 932, 675));
        root.UpdateLayout();
        if (window.Apply.ActualWidth < 100 || window.Addresses.ActualWidth < 200)
            throw new Exception("WPF layout failed");
        var bmp = new RenderTargetBitmap(932, 675, 96, 96, PixelFormats.Pbgra32);
        bmp.Render(root);
        var png = new PngBitmapEncoder();
        png.Frames.Add(BitmapFrame.Create(bmp));
        using var dest = File.Create(Path.Combine(AppContext.BaseDirectory,"ui.png"));
        png.Save(dest);
        Console.WriteLine("OK: WPF controls loaded and rendered");
    }
}
