using System.Collections.ObjectModel;
using System.ComponentModel;
using System.IO;
using System.Windows;
using System.Windows.Media;

namespace ReelBridgeSetup;

public partial class MainWindow : Window
{
    private readonly ObservableCollection<Folder> _folders = [];
    private readonly DraftStore _drafts;
    private readonly bool _admin, _store;
    private bool _dirty, _busy, _loaded, _hasDraft, _restoredDraft, _otherUser;
    private Reply _active = new();
    private string? _baseRevision;
    private bool HasShare => _loaded ? _active.Rev.Length > 0 : _store;
    private bool CanApply => _folders.Count > 0 || (HasShare && _baseRevision == null && NewPassword != null);
    private bool ReviewOnly => !_admin && HasShare && (!CanApply || (!_dirty && !_restoredDraft));
    private string[] Paths => _folders.Select(f => f.Path).ToArray();
    private bool PasswordOnly => _admin && _loaded && HasShare && NewPassword != null &&
        Paths.SequenceEqual((_active.Folders ?? []).Select(f => f.Path), StringComparer.OrdinalIgnoreCase);

    public MainWindow() : this(new DraftStore(), SetupEngine.IsAdmin(), Directory.Exists(SetupEngine.Home)) { }

    internal MainWindow(DraftStore drafts, bool admin, bool store)
    {
        _drafts = drafts;
        _admin = admin;
        _store = store;
        InitializeComponent();
        VersionLabel.Text = "v" + typeof(MainWindow).Assembly.GetName().Version!.ToString(3);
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
            RestoreDraft();
            await RefreshNetwork();
        }
        else await LoadAdmin();
    }

    private async Task LoadAdmin()
    {
        var launch = SetupEngine.ReadLaunch(Environment.GetCommandLineArgs());
        _otherUser = !launch.SameUser;
        if (!await Run("load")) return;
        if (!_otherUser) RestoreDraft();
        if (launch.Diagnose) await Run("check");
        if (_otherUser)
        {
            Message("管理员账号与原账号不同", (launch.Diagnose ? StatusDetail.Text + Environment.NewLine : "") +
                "草稿仍保存在原 Windows 账号下。请重新核对目录并填写密码，或使用原账号授权。", true);
            UpdateUi();
            return;
        }
        if (launch.Apply && _restoredDraft && _folders.Count > 0 && ValidPassword())
            await ConfirmAndSave();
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
        Empty.Visibility = _folders.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        EmptyTitle.Text = !_admin && _store ? "授权后查看已有共享" : "选择想在电视上使用的目录";
        EmptyHint.Text = !_admin && _store ? "也可以先添加新目录，或单独填写新密码" : "可添加不同磁盘上的多个文件夹";
        Controls.IsEnabled = !_busy;
        Busy.Visibility = _busy ? Visibility.Visible : Visibility.Collapsed;
        Apply.Content = _admin && !_loaded ? "重试读取" : ReviewOnly ? "管理共享" :
            PasswordOnly ? "更新密码" : "保存并共享";
        Apply.IsEnabled = !_busy && ((_admin && !_loaded) || ReviewOnly || CanApply);
        Revoke.Visibility = _loaded && (HasShare || File.Exists(Path.Combine(SetupEngine.Home,"pending.json")))
            ? Visibility.Visible : Visibility.Collapsed;
        ClearDraft.Visibility = _hasDraft ? Visibility.Visible : Visibility.Collapsed;
        SaveLocal.IsEnabled = !_busy && !_otherUser && (_folders.Count > 0 || NewPassword != null);
        Footer.Text = _otherUser ? "已切换管理员账号，未加载原用户草稿" :
            _dirty ? "更改尚未保存" : _hasDraft ? "仅保存在本机" :
            HasShare ? "已配置共享" : "可先保存，稍后共享";
        UpdatePasswordHint();
    }

    private void Populate(IEnumerable<Folder> folders, string password)
    {
        _folders.Clear();
        foreach (var folder in folders) _folders.Add(folder);
        SetPassword(password);
        _dirty = false;
    }

    internal void RestoreDraft()
    {
        _hasDraft = false;
        _restoredDraft = false;
        _baseRevision = _loaded ? _active.Rev : _store ? null : "";
        Populate(_active.Folders ?? [], _active.Password);
        try
        {
            var draft = _drafts.Load();
            if (draft is { PreviewOnly: true } && !_admin && HasShare)
            {
                // Only paths from our last successful apply are cached. Never reveal the active password here.
                _baseRevision = draft.BaseRevision;
                AddDraft(draft.Paths);
                Message("上次保存的共享目录", "点击「打开」查看文件，或点「管理共享」查看当前密码和共享设置。");
            }
            else if (draft is { PreviewOnly: false })
            {
                _hasDraft = true;
                if (_loaded && draft.BaseRevision != null && draft.BaseRevision != _active.Rev)
                {
                    Message("共享已在其他窗口中更改", "已显示最新共享，未应用旧草稿。请核对后重新编辑，或清除旧草稿。", true);
                    return;
                }
                if (draft.BaseRevision != null)
                {
                    _folders.Clear();
                    _baseRevision = draft.BaseRevision;
                }
                AddDraft(draft.Paths);
                if (draft.Password != null) SetPassword(draft.Password);
                _restoredDraft = true;
                Message("已恢复上次的设置", "点「保存并共享」即可生效。电视可以稍后连接。");
            }
            else
            {
                if (_admin && _loaded && HasShare && !_otherUser && draft?.BaseRevision != _active.Rev)
                {
                    // Also make shares from earlier versions available on the next non-admin launch.
                    try { _drafts.Save(new LocalDraft(Paths, null, _active.Rev, PreviewOnly: true)); }
                    catch (Exception) { /* A missing preview must not block access to the live settings. */ }
                }
                if (_active.Issues.Length != 0)
                    Message("需要检查", string.Join(Environment.NewLine, _active.Issues), true);
                else if (HasShare)
                    Message("已有共享设置", _admin ? "可直接编辑连接密码。仅更改密码时，点击「更新密码」即可。" :
                        "点击「管理共享」授权后查看已有目录和密码，也可以先设置新的密码。");
                else Message("先设置电脑，电视稍后连接", "选好目录、填好密码，点「保存并共享」。还没联网也可以先保存到本机。");
            }
        }
        catch (Exception)
        {
            _hasDraft = _drafts.Exists;
            Message("无法读取本机草稿", "请使用保存草稿的 Windows 账号。可清除损坏的草稿重新设置，已启用的共享不受影响。", true);
        }
        finally
        {
            _dirty = false;
            UpdateUi();
        }
    }

    private bool ValidPassword()
    {
        if (SetupInput.PasswordError(Password) is not string error) return true;
        Message("请检查连接密码", error, true);
        if (_show) Plain.Focus(); else Secret.Focus();
        return false;
    }

    internal bool SaveDraft()
    {
        if (_otherUser || !ValidPassword()) return false;
        if (!HasShare && Password.Length == 0) SetPassword(SetupInput.GeneratePassword());
        try
        {
            // Unread active shares are never replaced by a partial list of additions.
            _drafts.Save(new LocalDraft(Paths, NewPassword, _baseRevision));
            _dirty = false;
            _hasDraft = true;
            _restoredDraft = true;
            UpdateUi();
            Message("已保存到本机", HasShare
                ? "当前共享尚未更改。应用到共享后，电视才能使用新设置。"
                : "下次打开会恢复目录和密码。准备好后点「保存并共享」，无需开启电视。");
            return true;
        }
        catch (Exception)
        {
            Message("无法保存本机草稿", "请检查目录是否为本机路径，以及用户目录、磁盘空间和写入权限。也可以用管理员身份直接打开本工具并重新设置。", true);
            return false;
        }
    }

    private void SaveLocal_Click(object sender, RoutedEventArgs e) => SaveDraft();

    private void ClearDraft_Click(object sender, RoutedEventArgs e)
    {
        if (!Confirm("清除本机草稿", "放弃未应用的目录和密码？现有共享和磁盘文件不受影响。")) return;
        try { _drafts.Clear(); RestoreDraft(); }
        catch (Exception) { Message("无法清除草稿", "请检查当前用户的本机草稿目录权限。", true); }
    }

    internal void Accept(Reply reply, string op)
    {
        if (op is "load" or "save" or "check") PresentNetwork(reply);
        if (op != "check")
        {
            _active = reply;
            _baseRevision = reply.Rev;
            _loaded = true;
            Populate(reply.Folders ?? [], reply.Password);
        }
        if (op is "save" or "reset" or "remove")
        {
            _hasDraft = false;
            _restoredDraft = false;
            if (!_otherUser)
            {
                try
                {
                    if (op == "remove") _drafts.Clear();
                    else _drafts.Save(new LocalDraft(Paths, null, reply.Rev, PreviewOnly: true));
                }
                catch (Exception)
                {
                    try { _drafts.Clear(); } catch (Exception) { _hasDraft = _drafts.Exists; }
                    Message("系统设置已生效", "未能更新本机目录记录。下次打开请在管理员窗口核对实际共享配置。", true);
                    return;
                }
            }
        }
        if (reply.Issues.Length > 0)
            Message("需要检查", string.Join(Environment.NewLine, reply.Issues), true);
        else if (op == "check")
            Message("本机基础检查通过", "自检仅检查已应用的目录。若电视仍无法连接，请核对局域网、IP、密码、访客隔离和第三方防火墙。");
        else if (op == "save")
            Message("共享已保存", "电视可稍后连接。点击「显示」查看密码，首次连接时输入电脑 IP 和密码。电脑需保持开机、唤醒。");
        else if (op == "reset")
            Message("连接密码已更新", "请在电视上更新密码。已建立的连接可能要断开后才会使用新密码。");
        else if (op == "remove")
            Message("已撤销共享", "原始文件已保留。如需再次共享，请添加目录后启用。");
    }

    private async Task<bool> Run(string op, HomeNetwork? approvedHome = null)
    {
        if (_busy) return false;
        _busy = true;
        Message(op switch
        {
            "check" => "正在检查电脑网络与权限",
            "save" => "正在设置共享目录",
            "remove" => "正在撤销共享",
            "reset" => "正在更新连接密码",
            _ => "正在读取设置"
        }, "请稍候，处理期间请勿关闭窗口。");
        UpdateUi();
        try
        {
            var reply = await SetupEngine.Execute(op, _active.Rev, Paths, op is "save" or "reset" ? NewPassword : null,
                op == "save" ? approvedHome : null);
            if (!reply.Ok)
            {
                Message("操作未完成", reply.Error, true);
                return false;
            }
            Accept(reply, op);
            return true;
        }
        catch (Exception)
        {
            Message("无法完成 Windows 系统操作",
                "请确认 Windows PowerShell 5.1 及本地账号、SMB 和防火墙管理组件可用。若组织策略限制运行，请联系管理员。重新打开后检查实际保存结果。", true);
            return false;
        }
        finally { _busy = false; UpdateUi(); }
    }

    private void Elevate(bool diagnose = false)
    {
        if (_dirty && !SaveDraft()) return;
        try
        {
            SetupEngine.OpenAsAdmin(diagnose, !diagnose && !ReviewOnly && _restoredDraft);
            Close();
        }
        catch (Win32Exception e) when (e.NativeErrorCode == 1223)
        {
            Message("未获管理员授权", "共享没有变化。本机草稿可继续编辑。启用时请允许 Windows 权限请求。", true);
        }
        catch (Exception)
        {
            Message("无法切换到管理员模式", "请右键单击设置工具，选择「以管理员身份运行」后核对草稿。", true);
        }
    }

    private bool Confirm(string title, string text) => MessageBox.Show(this, text, title,
        MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No) == MessageBoxResult.Yes;

    private async void Apply_Click(object sender, RoutedEventArgs e)
    {
        if (_admin && !_loaded)
        {
            if (_dirty && !SaveDraft()) return;
            await LoadAdmin();
            return;
        }
        if (!ValidPassword()) return;
        if (!_admin && !HasShare && _networkBlocked)
        {
            if (_dirty && !SaveDraft()) return;
            await RefreshNetwork();
            if (_networkBlocked)
            {
                Message("设置已保存到本机，尚未启用共享", $"{NetworkState.Text}。{NetworkHint.Text}", true);
                return;
            }
        }
        if (!_admin) { Elevate(); return; }
        await ConfirmAndSave();
    }

    private async Task ConfirmAndSave()
    {
        if (PasswordOnly)
        {
            if (Confirm("更新连接密码", "仅更新 ReelBridgeTV 专用账号的密码，目录和网络设置保持不变。下次连接时电视需要输入新密码。确认更新？"))
                await Run("reset");
            return;
        }
        if (!_otherUser && _dirty && !SaveDraft() &&
            !Confirm("草稿未保存", "本机草稿无法写入。是否仅将当前窗口中的目录和密码应用到共享？")) return;
        if (_networkBlocked)
        {
            await RefreshNetwork();
            if (_networkBlocked)
            {
                Message("共享尚未启用", NetworkHint.Text, true);
                return;
            }
        }
        var home = _home;
        if (Confirm("确认共享", SharePrompt(home))) await Run("save", home);
    }

    internal string SharePrompt(HomeNetwork? home)
    {
        string network = home == null ? "" :
            $"确认「{home.Name}」（{home.Ip}）是你家的网络吗？\nWindows 将把这条连接设为「专用」，该网络上其他专用防火墙规则也会生效。\n\n";
        var selected = Paths;
        string paths = string.Join("\n", selected.Take(3).Select(path => path.Length <= 90 ? path : path[..40] + "…" + path[^46..]));
        if (_folders.Count > 3) paths += $"\n… 共 {_folders.Count} 个目录";
        string change = HasShare && NewPassword != null ? "同时更新电视连接密码。" : "";
        if ((_active.Folders ?? []).Any(f => !selected.Contains(f.Path, StringComparer.OrdinalIgnoreCase)))
            change += "已移出列表的目录将停止共享。";
        return $"{network}允许电视账号只读访问以下目录及其中的全部文件？{change}\n{paths}\n\n" +
            "将使用独立的电视账号，允许专用网络的本地子网连接 Windows 文件共享。其他共享仍按原权限访问。";
    }

    private async void Check_Click(object sender, RoutedEventArgs e)
    {
        if (!_admin) { Elevate(diagnose: true); return; }
        await Run("check");
    }

    private async void Revoke_Click(object sender, RoutedEventArgs e)
    {
        if (Confirm("撤销共享", "移除本工具设置的共享、授权、专用账号、防火墙规则和本机草稿。电视连接将中断，电脑中的媒体文件保留。确定继续？"))
            await Run("remove");
    }

    private void OnClosing(object? sender, CancelEventArgs e)
    {
        if (_busy) { e.Cancel = true; return; }
        if (!_dirty) return;
        if (_otherUser) { e.Cancel = !Confirm("退出设置", "放弃本次未保存的更改并退出？"); return; }
        var answer = MessageBox.Show(this, "将更改保存为本机草稿，供下次继续设置？此操作不会启用或修改共享。", "退出设置",
            MessageBoxButton.YesNoCancel, MessageBoxImage.Question, MessageBoxResult.Yes);
        e.Cancel = answer == MessageBoxResult.Cancel || (answer == MessageBoxResult.Yes && !SaveDraft());
    }
}
