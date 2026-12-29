using System.Collections.ObjectModel;
using System.ComponentModel;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using Microsoft.Win32;

namespace ReelBridgeSetup;

public partial class MainWindow : Window
{
    private readonly ObservableCollection<Folder> _folders = [];
    private readonly bool _admin = SetupEngine.IsAdmin();
    private readonly bool _store = Directory.Exists(SetupEngine.Home);
    private string _password = "", _rev = "";
    private bool _visible, _busy, _dirty, _loaded;

    public MainWindow()
    {
        InitializeComponent();
        Folders.ItemsSource = _folders;
        MaxHeight = SystemParameters.WorkArea.Height;
        MaxWidth = SystemParameters.WorkArea.Width;
        var logo = new DrawingGroup();
        using (var pen = logo.Open())
        {
            pen.DrawRoundedRectangle(Brushes.RoyalBlue, null, new Rect(0, 0, 32, 32), 8, 8);
            pen.DrawGeometry(Brushes.White, null, Geometry.Parse("M11,7 L25,16 L11,25 Z"));
        }
        Icon = new DrawingImage(logo);
    }

    private async void OnLoad(object sender, RoutedEventArgs e)
    {
        if (!_admin)
        {
            Message(_store ? "检测到本机设置" : "首次使用",
                _store ? "点击「管理共享」，授权后即可查看已保存的目录和连接信息。"
                       : "选择文件夹后点击「继续设置」。允许 Windows 权限请求后，在管理员窗口确认保存。");
            UpdateUi();
            return;
        }
        await Run("load");
        if (!_loaded) return;
        var launch = SetupEngine.ReadLaunch(Environment.GetCommandLineArgs());
        AddDraft(launch.Paths);
        if (launch.Diagnose) await Run("check");
    }

    private void Message(string title, string detail, bool warning = false)
    {
        StatusTitle.Text = title;
        StatusDetail.Text = detail;
        StatusCard.Background = new SolidColorBrush(warning
            ? Color.FromRgb(255, 239, 216) : Color.FromRgb(225, 237, 253));
        StatusTitle.Foreground = new SolidColorBrush(warning
            ? Color.FromRgb(151, 70, 15) : Color.FromRgb(14, 67, 143));
    }

    private void UpdateUi()
    {
        bool ready = !_busy && _loaded;
        Empty.Visibility = _folders.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        if (!_admin && _store)
        {
            EmptyTitle.Text = "授权后查看已有共享";
            EmptyHint.Text = "也可以先选择要追加的媒体目录";
        }
        Controls.IsEnabled = !_busy;
        Busy.Visibility = _busy ? Visibility.Visible : Visibility.Collapsed;
        Apply.Content = !_admin ? (_store ? "管理共享" : "继续设置") :
            !_loaded ? "重试读取" : "保存共享";
        Apply.IsEnabled = !_busy && (!_admin || !_loaded || _folders.Count > 0);
        Diagnose.IsEnabled = !_busy;
        Revoke.IsEnabled = ready && (_rev.Length > 0 || File.Exists(Path.Combine(SetupEngine.Home,"pending.json")));
        Reset.IsEnabled = ready && _rev.Length > 0 && !_dirty;
        Reveal.IsEnabled = _password.Length > 0;
        Reveal.Content = _visible ? "隐藏密码" : "显示密码";
        Secret.Text = _password.Length == 0 ? "—" : _visible ? _password : "••••••••••••••••";
        Footer.Text = !_admin ? "查看或更改设置需要管理员权限" : _dirty ? "尚有更改未保存" :
            _rev.Length > 0 ? "共享已配置" : "管理员模式";
    }

    private async Task Run(string op)
    {
        if (_busy) return;
        _busy = true;
        Message(op switch
        {
            "check" => "正在检查电脑网络与权限",
            "save" => "正在设置共享目录",
            "remove" => "正在撤销共享",
            "reset" => "正在重置专用密码",
            _ => "正在读取设置"
        }, "请稍候，处理期间请勿关闭窗口。");
        UpdateUi();
        try
        {
            var reply = await SetupEngine.Execute(op, _rev, _folders.Select(f => f.Path).ToArray());
            if (!reply.Ok)
            {
                Message("操作未完成", reply.Error, true);
                return;
            }
            if (op != "check")
            {
                _rev = reply.Rev;
                _password = reply.Password;
                _visible = op is "save" or "reset";
                _folders.Clear();
                foreach (var folder in reply.Folders ?? []) _folders.Add(folder);
                _loaded = true;
                _dirty = false;
            }
            if (op is "load" or "save" or "check")
                Addresses.Text = reply.Ips.Length > 0 ? string.Join(Environment.NewLine, reply.Ips) : "—";
            if (reply.Issues.Length != 0)
                Message("需要检查", string.Join(Environment.NewLine, reply.Issues), true);
            else if (op == "check")
                Message("本机基础检查通过", "若仍无法连接，请确认电视和电脑在同一局域网，核对 IP 及密码，检查路由器的访客隔离与第三方防火墙。自检仅检查已保存目录。");
            else if (op == "save")
                Message("共享已保存", "在电视上输入本机 IP 和专用密码。若曾添加过这台电脑，在电视端刷新目录即可。");
            else if (op == "reset")
                Message("密码已重置", "请在电视上更新专用密码。已建立的连接可能要断开后才会使用新密码。");
            else if (op == "remove")
                Message("已撤销共享", "原始媒体文件已保留。如需再次共享，请添加目录后保存。");
            else if (_rev.Length > 0)
                Message("已读取共享设置", "添加或移除目录后请重新保存。连接异常可点击右上角「连接自检」。");
            else Message("准备共享", "添加媒体目录后即可保存。请确保电视和电脑连接同一可信家庭网络。");
        }
        catch (Exception)
        {
            Message("无法完成 Windows 系统操作",
                "请确认 Windows PowerShell 5.1 及本地账号、SMB 和防火墙管理组件可用。若组织策略限制运行，请联系管理员。重新打开后检查实际保存结果。", true);
        }
        finally { _busy = false; UpdateUi(); }
    }

    private void AddDraft(string[] paths)
    {
        if (paths.Length == 0) return;
        int added = 0;
        foreach (string path in paths)
        {
            var name = Path.GetFileName(Path.TrimEndingDirectorySeparator(path));
            if (string.IsNullOrEmpty(name) || _folders.Any(f => f.Path.Equals(path, StringComparison.OrdinalIgnoreCase)))
                continue;
            _folders.Add(new Folder(name, path));
            added++;
        }
        if (added == 0) Message("没有新增目录","请不要选择整个磁盘或重复的目录。", true);
        else
        {
            _dirty = true;
            Message("请核对目录列表", "保存后，电视可读取所选文件夹中的所有文件。请移除包含敏感内容的目录。");
        }
        UpdateUi();
    }

    private void Add_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFolderDialog { Title = "选择媒体目录（可多选）", Multiselect = true };
        if (dialog.ShowDialog(this) == true) AddDraft(dialog.FolderNames);
    }
    private void Remove_Click(object sender, RoutedEventArgs e)
    {
        _folders.Remove((Folder)((Button)sender).Tag);
        _dirty = true;
        Message("列表已更改", _folders.Count == 0 && _rev.Length > 0 ?
            "如需停止全部共享，请点击「撤销共享」。" : "点击保存后生效。移除目录不会删除里面的文件。");
        UpdateUi();
    }

    private void Elevate(bool diagnose = false)
    {
        try
        {
            SetupEngine.OpenAsAdmin(_folders.Select(f => f.Path).ToArray(), diagnose);
            _dirty = false;
            Close();
        }
        catch (Win32Exception e) when (e.NativeErrorCode == 1223)
        {
            Message("未获管理员授权", "设置没有改变。请再次点击并在权限窗口选择「是」，或请管理员协助。", true);
        }
        catch (Exception)
        {
            Message("无法切换到管理员模式", "请右键单击设置工具，选择「以管理员身份运行」，然后重新选择目录。", true);
        }
    }
    private bool Confirm(string title, string text) => MessageBox.Show(this, text, title,
        MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No) == MessageBoxResult.Yes;

    private async void Apply_Click(object sender, RoutedEventArgs e)
    {
        if (!_admin) { Elevate(); return; }
        if (!_loaded) { await Run("load"); return; }
        if (Confirm("保存共享", $"将为列表内的 {_folders.Count} 个目录及全部子文件配置只读共享，取消已移除目录的共享。请核对目录是否包含非媒体文件。\n\n工具将创建或沿用本机 ReelBridgeTV 专用账号，并允许专用网络的本地子网通过 TCP 445 访问 Windows 文件共享服务。这可能使电脑上已有的共享也能从本地网络连接。\n\n确认保存在此可信网络中使用的设置？"))
            await Run("save");
    }
    private async void Check_Click(object sender, RoutedEventArgs e)
    {
        if (!_admin) { Elevate(diagnose: true); return; }
        await Run("check");
    }
    private async void Revoke_Click(object sender, RoutedEventArgs e)
    {
        if (Confirm("撤销共享", "移除本工具设置的共享、授权、专用账号及防火墙规则。电视连接将中断，电脑中的媒体文件保留。确定继续？"))
            await Run("remove");
    }
    private async void Reset_Click(object sender, RoutedEventArgs e)
    {
        if (Confirm("重置专用密码", "电视下次连接需重新输入密码。确定继续？")) await Run("reset");
    }
    private void Reveal_Click(object sender, RoutedEventArgs e) { _visible = !_visible; UpdateUi(); }
    private void OnClosing(object? sender, CancelEventArgs e)
    {
        e.Cancel = _busy || (_dirty && !Confirm("退出设置", "放弃尚未保存的更改并退出？"));
    }
}
