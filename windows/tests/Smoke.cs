using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using ReelBridgeSetup;

internal static class Smoke
{
    private static void Check(bool condition, string detail)
    {
        if (!condition) throw new Exception(detail);
    }

    [STAThread]
    public static void Main()
    {
        DraftChecks.Run();
        var launch = SetupEngine.ReadLaunch(["tool", "--check", SetupEngine.CurrentSid()]);
        Check(launch.Diagnose && launch.SameUser &&
              !launch.Apply && SetupEngine.ReadLaunch(["tool", "--apply", SetupEngine.CurrentSid()]).Apply &&
              !SetupEngine.ReadLaunch(["tool", "--apply", "another-user"]).Apply &&
              !SetupEngine.ReadLaunch(["tool", "--review", "another-user"]).SameUser &&
              !SetupEngine.ReadLaunch(["tool", "--save", "value"]).Apply,
              "Unexpected behavior for elevated launch");
        Console.WriteLine("OK: only the intended Windows account can restore its draft");
        if (!SetupEngine.IsAdmin())
        {
            Reply res = SetupEngine.Execute("load", "", []).GetAwaiter().GetResult();
            Check(!res.Ok && res.Error.Contains("管理员"), "Missing permission guidance");
            var net = SetupEngine.Execute("network", "", []).GetAwaiter().GetResult();
            Check(net.Ok && net.Password == "" && net.Rev == "" && net.Folders == null &&
                  (net.Ips.Length > 0 || net.Issues.Length > 0) && (net.Home == null ||
                  net.Home is { Index: > 0, Name.Length: > 0, Ip.Length: > 0, Id.Length: > 0, Alias.Length: > 0 }),
                  "Network preview failed");
            Console.WriteLine("OK: unprivileged network check and privileged data separation");
        }
        foreach (var invalid in new[] { "1", "12", "123", " leading", "trailing ", "line\nbreak", new string('x',129) })
            Check(SetupInput.PasswordError(invalid) != null, "Invalid password accepted");
        foreach (var valid in new[] { "", "0123", "short", "12345678", "My Tv #电视", new string('x',128) })
            Check(SetupInput.PasswordError(valid) == null, "Valid password blocked");

        var root = Directory.CreateTempSubdirectory("ReelBridgeTV-Ui-");
        var store = new DraftStore(root.FullName);
        var folder = root.CreateSubdirectory("测试 [1] & music");
        try
        {
            var open = SetupInput.Explorer(folder.FullName);
            Check(open.ArgumentList.Count == 1 && open.ArgumentList[0] == folder.FullName &&
                  Path.GetFileName(open.FileName) == "explorer.exe" && !open.UseShellExecute, "Explorer arguments");
            foreach (var path in new[] { @"\\server\share", "not-local", Path.Combine(root.FullName,"Missing") })
            {
                try { SetupInput.Explorer(path); throw new Exception("Invalid folder accepted"); }
                catch (DirectoryNotFoundException) { }
            }
            Console.WriteLine("OK: Explorer uses one local folder argument, missing or invalid folders rejected");
            _ = new App();
            var first = new MainWindow(store,false,false);
            first.RestoreDraft();
            first.PresentNetwork(new Reply { Ok=true, Network="public" });
            first.Secret.Password = "123";
            Check(!first.SaveDraft() && !store.Exists, "Short password saved");
            const string sample = "0123";
            first.Secret.Password = sample;
            Click(first.SaveLocal);
            Check(store.Load() is { Paths.Length: 0, Password: sample }, "Offline password-only draft");
            var window = new MainWindow(store, false, false);
            window.RestoreDraft();
            Check(window.Secret.Password == sample && window.Plain.Visibility == Visibility.Collapsed, "Password restore");
            Click(window.Reveal);
            Check(window.Plain.Text == sample, "Reveal");
            Click(window.Reveal);
            Check(window.Secret.Password == sample && window.Plain.Text == "", "Hide");
            window.AddDraft([@"D:\电影", @"E:\音乐", @"D:\电影"]);
            var home = new HomeNetwork("家里的网络", "以太网", "192.168.1.10", "demo", 3);
            window.PresentNetwork(new Reply { Ok=true, Network="public", Home=home });
            Check(window.Addresses.Text == home.Ip && window.NetworkHint.Text.Contains(home.Name) &&
                  window.NetworkSettings.Visibility == Visibility.Collapsed &&
                  window.Apply.Content as string == "保存并共享", "Simple family network workflow");
            string prompt = window.SharePrompt(home);
            Check(prompt.Contains(home.Name) && prompt.Contains(home.Ip) && prompt.Contains(@"E:\音乐") &&
                !prompt.Contains(sample) && !window.SharePrompt(null).Contains(home.Name), "Wrong consent details");
            Render(window, 984, 672, "home.png");
            window.PresentNetwork(new Reply { Ok=true, Network="public" });
            Check(window.NetworkState.Text.Contains("公用") && window.NetworkSettings.Visibility == Visibility.Visible, "Public network guidance");
            Click(window.SaveLocal);
            Check(store.Load() is { Paths.Length: 2, Password: sample } && window.Apply.IsEnabled,
                  "Offline folders and password save");
            Render(window, 984, 672, "ui.png");
            Render(window, 790, 508, "small.png");
            var rows = Descendants(window.Folders).OfType<Button>().Where(b => b.Content as string == "打开").ToList();
            Check(rows.Count == 2 && rows[1].DataContext is Folder { Path: @"E:\音乐" }, "Folder buttons");
            var menus = Descendants(window.Folders).OfType<Border>().Where(b => b.ContextMenu != null).ToList();
            Check(menus.Count == 2, "Missing folder menus");
            menus[1].ContextMenu!.PlacementTarget = menus[1];
            Dispatcher.CurrentDispatcher.Invoke(() => { }, DispatcherPriority.Background);
            Check(menus[1].ContextMenu!.DataContext is Folder { Path: @"E:\音乐" }, "Wrong menu target");
            var admin = new MainWindow(store, true, false);
            admin.Accept(new Reply { Ok=true, Ips=["192.168.1.10"] }, "load");
            admin.RestoreDraft();
            Check(admin.Secret.Password == sample && admin.Folders.Items.Count == 2, "Draft lost in admin window");
            var live = new Reply { Ok=true, Rev="rev1", Password=sample, Ips=["192.168.1.10"],
                Folders=[new("电影", @"D:\电影"), new("音乐", @"E:\音乐")] };
            admin.Accept(live, "save");
            admin.RestoreDraft();
            Check(store.Load() is { PreviewOnly: true, Password: null }, "Active password retained in preview");
            Render(admin, 984, 672, "live.png");
            var preview = new MainWindow(store,false,true);
            preview.RestoreDraft();
            Check(preview.Folders.Items.Count == 2 && preview.Secret.Password == "" &&
                preview.Apply.Content as string == "管理共享", "Non-admin folder preview");
            Click(preview.Generate);
            Check(preview.Plain.Text.Length == 16 && preview.Apply.Content as string == "保存并共享", "Random password");
            Click(preview.SaveLocal);
            admin.RestoreDraft();
            Check(admin.Apply.Content as string == "更新密码" && admin.Secret.Password == preview.Plain.Text,
                "Password-only update should not require active network");
            admin.AddDraft([@"F:\片库"]);
            Check(admin.Apply.Content as string == "保存并共享", "Combined apply not selected");
            store.Save(new LocalDraft([@"G:\追加"], null, null));
            admin.RestoreDraft();
            Check(admin.Folders.Items.Count == 3 && admin.Secret.Password == sample, "Partial draft replaced active list");
            store.Save(new LocalDraft([@"G:\旧草稿"], "OtherSecret", "stale"));
            admin.RestoreDraft();
            Check(admin.Folders.Items.Count == 2 && admin.Secret.Password == sample, "Stale draft replaced active list");
            store.Clear();
            admin.RestoreDraft();
            Check(store.Load() is { PreviewOnly: true, Password: null, Paths.Length: 2 }, "Missing preview on upgrade");
            var old = new MainWindow(store, false, true);
            old.RestoreDraft();
            Render(old, 984, 672, "preview.png");
            var remove = Descendants(old.Folders).OfType<Button>().Where(b => b.Content as string == "移除").ToList();
            foreach (var button in remove) Click(button);
            Check(old.Folders.Items.Count == 0 && old.Apply.IsEnabled && old.Apply.Content as string == "管理共享",
                "Cannot manage sharing after removing last preview folder");
            admin.Accept(new Reply { Ok=true }, "remove");
            Check(!store.Exists, "Revocation did not clear preview");
            Console.WriteLine("OK: WPF offline setup, recovery, directory actions, preview and password updates");
        }
        finally
        {
            store.Clear();
            folder.Delete();
            root.Delete();
        }
    }

    private static IEnumerable<DependencyObject> Descendants(DependencyObject parent)
    {
        for (int i = 0; i < VisualTreeHelper.GetChildrenCount(parent); i++)
        {
            var child = VisualTreeHelper.GetChild(parent, i);
            yield return child;
            foreach (var descendant in Descendants(child)) yield return descendant;
        }
    }

    private static void Click(Button button)
    {
        Check(button.IsEnabled, "Action unavailable");
        button.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
    }

    private static void Render(MainWindow window, int width, int height, string name)
    {
        var root = (Grid)window.Content;
        root.Background = window.Background;
        root.Measure(new Size(width, height));
        root.Arrange(new Rect(0, 0, width, height));
        root.UpdateLayout();
        Check(window.Apply.ActualWidth >= 100 && window.Addresses.ActualWidth >= 200 &&
              window.Secret.ActualWidth >= 125, "WPF layout failed");
        var version = window.VersionLabel;
        var assembly = typeof(MainWindow).Assembly.GetName().Version!;
        Check(version.Text == $"v{assembly.Major}.{assembly.Minor}.{assembly.Build}" &&
              version.ActualWidth > 0 && version.ActualHeight > 0 &&
              version.TranslatePoint(new Point(version.ActualWidth, 0), window.NetworkState).X < -10,
              $"Version missing or overlapping network status at {width}x{height}");
        var bmp = new RenderTargetBitmap(width, height, 96, 96, PixelFormats.Pbgra32);
        var background = new DrawingVisual();
        using (var canvas = background.RenderOpen())
            canvas.DrawRectangle(window.Background, null, new Rect(0, 0, width, height));
        bmp.Render(background);
        bmp.Render(root);
        var png = new PngBitmapEncoder();
        png.Frames.Add(BitmapFrame.Create(bmp));
        using var dest = File.Create(Path.Combine(AppContext.BaseDirectory, name));
        png.Save(dest);
    }
}
