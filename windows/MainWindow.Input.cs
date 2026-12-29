using System.Diagnostics;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using Microsoft.Win32;

namespace ReelBridgeSetup;

public partial class MainWindow
{
    private bool _editing, _show, _probing;
    private int _networkVersion;
    private bool _networkBlocked;
    private HomeNetwork? _home;
    private string Password => _show ? Plain.Text : Secret.Password;
    private string? NewPassword => Password.Length == 0 || Password == _active.Password ? null : Password;

    private void SetPassword(string password, bool show = false)
    {
        _editing = true;
        _show = show;
        Secret.Visibility = show ? Visibility.Collapsed : Visibility.Visible;
        Plain.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
        Secret.Password = show ? "" : password;
        Plain.Text = show ? password : "";
        Reveal.Content = show ? "隐藏" : "显示";
        _editing = false;
        UpdatePasswordHint();
    }

    private void SelectPassword(object sender, KeyboardFocusChangedEventArgs e)
    {
        if (sender is PasswordBox box) box.SelectAll();
        if (sender is TextBox text) text.SelectAll();
    }

    private void PasswordChanged(object sender, RoutedEventArgs e)
    {
        if (_editing || !IsInitialized) return;
        _dirty = true;
        UpdateUi();
    }

    private void UpdatePasswordHint()
    {
        bool empty = Password.Length == 0;
        Placeholder.Visibility = empty ? Visibility.Visible : Visibility.Collapsed;
        Placeholder.Text = HasShare ? "输入新密码，留空保留原密码" : "输入自定义密码";
        Reveal.IsEnabled = !empty;
        var error = SetupInput.PasswordError(Password);
        PasswordHint.Text = error ?? (HasShare
            ? "8–128 个字符。修改后在电视上输入新密码。"
            : "8–128 个字符，区分大小写。留空将自动生成。");
        PasswordHint.Foreground = new SolidColorBrush(error == null
            ? Color.FromRgb(206,220,237) : Color.FromRgb(255,194,127));
        PasswordState.Text = HasShare && NewPassword != null ? "新密码尚未应用到共享。" :
            ReviewOnly ? "点击「管理共享」可查看当前密码。" :
            HasShare ? "首次连接时在电视输入此密码。" :
            "无需开启电视，电脑可独立完成设置。";
    }

    private void Generate_Click(object sender, RoutedEventArgs e)
    {
        SetPassword(SetupInput.GeneratePassword(), true);
        _dirty = true;
        UpdateUi();
        Message("已生成新密码", "可以直接编辑。请保存到本机，或应用到共享后再用于连接。");
    }

    private void Reveal_Click(object sender, RoutedEventArgs e) => SetPassword(Password, !_show);

    internal void AddDraft(string[] paths)
    {
        if (paths.Length == 0) return;
        int added = 0;
        foreach (string path in paths)
        {
            if (!SetupInput.LocalPath(path)) continue;
            string normalized = System.IO.Path.TrimEndingDirectorySeparator(path);
            if (_folders.Any(f => f.Path.Equals(normalized, StringComparison.OrdinalIgnoreCase))) continue;
            _folders.Add(new Folder(System.IO.Path.GetFileName(normalized), normalized));
            added++;
        }
        if (added == 0) Message("没有新增目录", "请选择本机磁盘中的文件夹，避免重复、整个磁盘或网络路径。", true);
        else
        {
            _dirty = true;
            Message("请核对目录列表", "点击「打开」或右键查看文件夹。启用共享后，电视可以读取目录内的所有文件。");
        }
        UpdateUi();
    }

    private void Add_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFolderDialog { Title = "选择媒体目录（可多选）", Multiselect = true };
        if (dialog.ShowDialog(this) == true) AddDraft(dialog.FolderNames);
    }

    private void OpenFolder_Click(object sender, RoutedEventArgs e)
    {
        if (_busy || sender is not FrameworkElement { DataContext: Folder folder }) return;
        try
        {
            using var explorer = Process.Start(SetupInput.Explorer(folder.Path));
        }
        catch (Exception)
        {
            Message("无法打开目录", $"请确认本地磁盘在线、目录未移动，并检查读取权限。\n{folder.Path}", true);
        }
    }

    private void Remove_Click(object sender, RoutedEventArgs e)
    {
        _folders.Remove((Folder)((Button)sender).Tag);
        _dirty = true;
        Message("列表已更改", _folders.Count == 0 && HasShare ?
            "要停止全部共享，请在管理员窗口点击「撤销共享」。" : "应用到共享后生效。移除目录不会删除里面的文件。");
        UpdateUi();
    }

    private void NetworkSettings_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            using var settings = Process.Start(new ProcessStartInfo("ms-settings:network-status") { UseShellExecute = true });
        }
        catch (Exception)
        {
            Message("请手动打开网络设置", "进入 Windows「设置 → 网络和 Internet」查看当前网络。仅将可信家庭网络设为专用。", true);
        }
    }

    private async void Refresh_Click(object sender, RoutedEventArgs e) => await RefreshNetwork();

    // Local drafts, directory browsing and password input remain usable during this read-only query.
    private async Task RefreshNetwork()
    {
        if (_probing) return;
        _probing = true;
        int version = ++_networkVersion;
        Refresh.IsEnabled = false;
        try
        {
            var reply = await SetupEngine.Execute("network", "", []).WaitAsync(TimeSpan.FromSeconds(12));
            if (version == _networkVersion) PresentNetwork(reply);
        }
        catch (Exception)
        {
            if (version == _networkVersion) PresentNetwork(new Reply());
        }
        finally
        {
            _probing = false;
            Refresh.IsEnabled = true;
        }
    }

    internal void PresentNetwork(Reply reply)
    {
        _networkVersion++;
        bool connected = reply.Ok && reply.Ips.Length > 0;
        _home = !connected && reply.Ok && reply.Network == "public" ? reply.Home : null;
        _networkBlocked = !connected && _home == null &&
            reply.Network is "public" or "offline" or "unavailable" or "no-ip";
        NetworkState.Text = connected ? "局域网已连接" : _home != null ? "已找到局域网" : reply.Network switch
        {
            "public" => "当前网络为公用",
            "offline" => "电脑未联网",
            "unavailable" => "未接入专用网络",
            "no-ip" => "未找到局域网地址",
            _ => "网络状态未知"
        };
        NetworkState.Foreground = new SolidColorBrush(connected || _home != null ? Color.FromRgb(9,119,91) : Color.FromRgb(154,83,7));
        Addresses.Text = connected ? string.Join(Environment.NewLine, reply.Ips) : _home?.Ip ?? "—";
        NetworkSettings.Visibility = connected || _home != null ? Visibility.Collapsed : Visibility.Visible;
        NetworkHint.Text = connected ? "电视上输入电脑 IP 和连接密码即可。播放时请保持电脑开机。" :
            _home != null ? $"已连接「{_home.Name}」。共享时请确认这是家里的网络。" :
            reply.Network == "offline" ? "可先保存到本机。连接家里的网络后再点刷新。" :
            reply.Network == "no-ip" ? "请检查家庭网络、网线和路由器的地址分配，稍后刷新。" :
            _networkBlocked ? "可先保存到本机。启用共享前，请将可信家庭网络设为「专用」，再点刷新。" :
            "网络检查暂不可用。可先保存到本机，稍后点刷新。";
    }
}
