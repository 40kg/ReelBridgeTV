# Windows PowerShell 5.1 x64. Loaded from an embedded resource, never a temp script.
# The request and reply cross anonymous pipes; passwords are never process arguments.
param([object]$Request, [switch]$DefinitionsOnly)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$WarningPreference = 'SilentlyContinue'
$UserName = 'ReelBridgeTV'
$Root = [IO.Path]::Combine([Environment]::GetFolderPath('ProgramFiles'),'ReelBridgeTV.Share')
$Catalog = [IO.Path]::Combine($Root,'Catalog')
$Index = [IO.Path]::Combine($Catalog,'index.json')
$Settings = [IO.Path]::Combine($Root,'settings.json')
$Journal = [IO.Path]::Combine($Root,'pending.json')
$Utf8 = [Text.UTF8Encoding]::new($false)
$Issues = [Collections.Generic.List[string]]::new()
$script:Ips = @()
$script:Stage = '准备'
$script:Help = '请用管理员权限重新打开设置工具。'

function Reject([string]$message) { throw "RBT|$message" }
function Write-Data($path, $obj) {
    $json = ConvertTo-Json -InputObject $obj -Depth 10 -Compress
    $tmp = $path + '.tmp'
    [IO.File]::WriteAllText($tmp, $json, $Utf8)
    if ([IO.File]::Exists($path)) {
        [IO.File]::Replace($tmp,$path,$path+'.bak')
        # Commit is complete. Never roll back the new account password just because
        # a stale backup is locked by an indexer. Revocation also removes backups.
        try { [IO.File]::Delete($path+'.bak') } catch { $Issues.Add('旧设置副本暂时被占用，关闭其他设置窗口后重新保存。') }
    }
    else { [IO.File]::Move($tmp, $path) }
}
function New-Password {
    $sets = @('ABCDEFGHJKLMNPQRSTUVWXYZ','abcdefghijkmnpqrstuvwxyz','23456789')
    $chars = $sets -join ''
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        do {
            $result = ''
            $bytes = New-Object byte[] 40
            while ($result.Length -lt 16) {
                $rng.GetBytes($bytes)
                foreach ($b in $bytes) {
                    if ($b -ge (256 - (256 % $chars.Length))) { continue }
                    $result += $chars[$b % $chars.Length]
                    if ($result.Length -eq 16) { break }
                }
            }
        } while ($result -cnotmatch '[a-z]' -or $result -cnotmatch '[A-Z]' -or $result -notmatch '[0-9]')
        return $result
    } finally { $rng.Dispose() }
}
function Protect-Password($password) {
    return [Convert]::ToBase64String([Security.Cryptography.ProtectedData]::Protect($Utf8.GetBytes($password), $null, 'LocalMachine'))
}
function Read-Password($state) {
    return $Utf8.GetString([Security.Cryptography.ProtectedData]::Unprotect([Convert]::FromBase64String($state.secret),$null,'LocalMachine'))
}
function Check-LocalPath([string]$path) {
    if ($path -notmatch '^[a-zA-Z]:\\[^\\]' -or $path.Substring(2).Contains(':') -or $path -match '[\. ](\\|$)') {
        Reject "只可共享本机磁盘中的普通文件夹，请避开整个盘符、网络路径或特殊目录。位置 $path"
    }
    $folder = [IO.DirectoryInfo]::new($path)
    if (!$folder.Parent -or !$folder.Exists) { Reject "无法读取 $path，请确认磁盘在线、盘符未变且目录未被移动。" }
    $drive = [IO.DriveInfo]::new($folder.Root.FullName)
    if ($drive.DriveType -notin @('Fixed','Removable') -or $drive.DriveFormat -notin @('NTFS','ReFS')) {
        Reject "无法为 $path 设置专用只读权限。请使用本地 NTFS 或 ReFS 磁盘中的文件夹。"
    }
    $path = $folder.FullName.TrimEnd('\')
    foreach ($restricted in @($env:windir,$env:ProgramFiles,([Environment]::GetFolderPath('ProgramFilesX86')),$env:ProgramData)) {
        if ($restricted -and ($path+'\').StartsWith($restricted+'\',[StringComparison]::OrdinalIgnoreCase)) {
            Reject "请从系统目录以外选择媒体文件夹。位置 $path"
        }
    }
    while ($folder) {
        if (($folder.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { Reject "$path 包含目录链接，请改选实际存放媒体的文件夹。" }
        $folder = $folder.Parent
    }
    return $path
}
function New-Folders($paths, $previous) {
    $rows = @()
    $names = @{}
    foreach ($raw in $paths) {
        $path = Check-LocalPath $raw
        foreach ($row in $rows) {
            if (($path+'\').StartsWith($row.path+'\',[StringComparison]::OrdinalIgnoreCase) -or
                ($row.path+'\').StartsWith($path+'\',[StringComparison]::OrdinalIgnoreCase)) {
                Reject "$path 与 $($row.path) 重复或互相包含。父目录已经包含所有子目录，请只保留一个。"
            }
        }
        $base = [IO.Path]::GetFileName($path)
        $name = $base
        $n = 2
        while ($names.ContainsKey($name)) { $name = "$base ($n)"; $n++ }
        $names[$name] = $true
        $share = 'RBT_'+[Guid]::NewGuid().ToString('N')
        foreach ($entry in $previous) { if ($entry.path -eq $path) { $share = $entry.share } }
        $rows += [pscustomobject]@{ path=$path; name=$name; share=$share }
    }
    if (!$rows.Count) { Reject '尚未选择目录。若要停止共享，请使用「撤销共享」。' }
    return $rows
}
function Get-Index($state) {
    $entries = @($state.folders | ForEach-Object { [pscustomobject]@{ name=$_.name; share=$_.share } })
    return [ordered]@{version=1; folders=$entries}
}
function Read-State($file) {
    if (![IO.File]::Exists($file)) { return $null }
    $s = ConvertFrom-Json -InputObject ([IO.File]::ReadAllText($file,$Utf8))
    if ($s.id -notmatch '^[a-f0-9]{32}$' -or $s.rev -notmatch '^[a-f0-9]{32}$' -or !$s.secret) { Reject '设置文件不完整。请检查系统磁盘及目录权限，不会覆盖原有设置。' }
    return $s
}
function Verify-Store {
    if (![IO.Directory]::Exists($Root)) { return }
    $folder = [IO.DirectoryInfo]::new($Root)
    $acl = $folder.GetAccessControl('Access')
    $allowed = @('S-1-5-32-544','S-1-5-18')
    $other = @($acl.GetAccessRules($true,$true,[Security.Principal.SecurityIdentifier]) |
        Where-Object { $_.IdentityReference.Value -notin $allowed })
    if (!$acl.AreAccessRulesProtected -or $other.Count) {
        Reject '设置目录权限异常，或已有同名文件夹。请让管理员核对 Program Files\ReelBridgeTV.Share 的来源和访问权限。'
    }
    foreach ($file in @($Root,$Catalog,$Settings,$Journal,$Index)) {
        if (([IO.Directory]::Exists($file) -or [IO.File]::Exists($file)) -and
            ([IO.File]::GetAttributes($file) -band [IO.FileAttributes]::ReparsePoint)) {
            Reject '设置目录存在目录链接，无法安全读取。请让管理员检查 ReelBridgeTV.Share 目录。'
        }
    }
}
function Create-Store {
    if ([IO.Directory]::Exists($Root)) { return }
    $acl = New-Object Security.AccessControl.DirectorySecurity
    $acl.SetAccessRuleProtection($true,$false)
    foreach ($id in 'S-1-5-32-544','S-1-5-18') {
        $sid = [Security.Principal.SecurityIdentifier]::new($id)
        $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($sid,'FullControl','ContainerInherit,ObjectInherit','None','Allow'))
    }
    [void][IO.Directory]::CreateDirectory($Root,$acl)
}
function Access-Rule($sid) {
    $id = [Security.Principal.SecurityIdentifier]::new($sid)
    return [Security.AccessControl.FileSystemAccessRule]::new($id,'ReadAndExecute','ContainerInherit,ObjectInherit','None','Allow')
}
function Set-FolderRead($path,$sid,[bool]$grant) {
    if (![IO.Directory]::Exists($path)) { if (!$grant) { return }; Reject "目录不可用，请确认磁盘或盘符。位置 $path" }
    if ($path -ne $Catalog) { [void](Check-LocalPath $path) }
    $dir = [IO.DirectoryInfo]::new($path)
    $acl = $dir.GetAccessControl('Access')
    $rule = Access-Rule $sid
    if ($grant) { $acl.AddAccessRule($rule) } else { $acl.RemoveAccessRuleSpecific($rule) }
    $dir.SetAccessControl($acl)
}
function Find-Share($name) {
    return Get-SmbShare | Where-Object { $_.Name -eq $name } | Select-Object -First 1
}
function Verify-Share($name,$path,$tag) {
    $share = Find-Share $name
    if ($share -and ($share.Description -ne $tag -or $share.Path -ne $path)) {
        Reject "共享 $name 已存在或被修改。为保护现有文件，请先在「计算机管理 → 共享文件夹」核对名称和路径。"
    }
    return $share
}
function Add-Share($name,$path,$tag) {
    $account = "$env:COMPUTERNAME\$UserName"
    if (!(Verify-Share $name $path $tag)) {
        New-SmbShare -Name $name -Path $path -Description $tag -ReadAccess $account -CachingMode None -FolderEnumerationMode AccessBased | Out-Null
    }
    $entries = @(Get-SmbShareAccess -Name $name)
    if ($entries.Count -ne 1 -or $entries[0].AccountName -ne $account -or $entries[0].AccessControlType -ne 'Allow' -or $entries[0].AccessRight -ne 'Read') {
        Reject "共享 $name 的权限与专用只读账号不一致。请核对 Windows 共享权限后重新保存。"
    }
}
function Remove-ManagedShare($name,$path,$tag) {
    if (Verify-Share $name $path $tag) { Remove-SmbShare -Name $name -Force }
}
function Find-Account($state) {
    $user = Get-LocalUser | Where-Object { $_.Name -eq $UserName }
    if ($user -and (!$state -or $user.Description -ne ('RBT-'+$state.id) -or ($state.sid -and $user.SID.Value -ne $state.sid))) {
        Reject "本机已有同名账号 $UserName，或账号归属已变更。请检查「计算机管理 → 本地用户和组」，不会修改其他账号。"
    }
    return $user
}
function Get-Rule($id) {
    return Get-NetFirewallRule -PolicyStore PersistentStore -Name ('ReelBridgeTV-'+$id) -ErrorAction SilentlyContinue
}
function Verify-Rule($state) {
    $rule = Get-Rule $state.id
    if ($rule -and $rule.Description -ne ('RBT-'+$state.id)) { Reject '检测到防火墙规则名称冲突，请在 Windows Defender 防火墙的入站规则中检查 ReelBridgeTV。' }
    return $rule
}
function Clear-Config($from,$keep) {
    if (!$from) { return }
    $tag = 'RBT-'+$from.id
    if (!$keep) { Remove-ManagedShare $UserName $Catalog $tag }
    foreach ($f in $from.folders) {
        if ($keep -and $f.share -in $keep.folders.share) { continue }
        Remove-ManagedShare $f.share $f.path $tag
        if ($from.sid) { Set-FolderRead $f.path $from.sid $false }
    }
    if ($keep) { return }
    if (Verify-Rule $from) { Remove-NetFirewallRule -Name ('ReelBridgeTV-'+$from.id) }
    $u = Find-Account $from
    if ($u) { Remove-LocalUser -SID $u.SID }
    if ($from.sid) { Set-FolderRead $Catalog $from.sid $false }
    [IO.File]::Delete($Index)
}
function Repair-Journal {
    $pending = Read-State $Journal
    if (!$pending) { return }
    $active = Read-State $Settings
    if ($active -and $pending.rev -eq $active.rev) {
        Clear-Config $pending.previous $active
    } else {
        Clear-Config $pending $active
    }
    if ($active) { Write-Data $Index (Get-Index $active) }
    [IO.File]::Delete($Journal)
}
function Get-Network {
    $profiles = @(Get-NetConnectionProfile -ErrorAction SilentlyContinue | Where-Object { $_.NetworkCategory -eq 'Private' })
    $script:Ips = @(foreach ($profile in $profiles) {
        Get-NetIPAddress -AddressFamily IPv4 -InterfaceIndex $profile.InterfaceIndex -ErrorAction SilentlyContinue |
            Where-Object { $_.AddressState -eq 'Preferred' -and !$_.SkipAsSource -and $_.IPAddress -notlike '169.254.*' } |
            ForEach-Object { $_.IPAddress }
    })
    if (!$profiles.Count) { $Issues.Add('没有专用网络。在 Windows「设置 → 网络和 Internet」选择当前网络，仅在可信家庭网络中将网络配置文件改为「专用」。') }
    elseif (!$Ips.Count) { $Issues.Add('未找到可用 IPv4 地址。请检查 Wi-Fi、网线和路由器 DHCP 设置。') }
    if ((Get-Service -Name LanmanServer).Status -ne 'Running') { $Issues.Add('Windows 文件共享服务未运行。打开 services.msc，检查并启动 Server (LanmanServer) 服务。') }
    elseif (!(Get-SmbServerConfiguration).EnableSMB2Protocol) { $Issues.Add('SMB 2/3 已停用，请联系管理员恢复 Windows 文件共享服务。无需启用 SMB 1。') }
}
function Save-Config($old,$paths) {
    $script:Stage = '检查目录'
    $script:Help = '请检查磁盘类型、目录是否存在以及当前账号是否拥有读取和管理目录权限。'
    $folders = @(New-Folders $paths $old.folders)
    $script:Stage = '检查网络'
    $script:Help = '请检查网卡、Server 服务和 SMB 2/3。'
    Get-Network
    if ($Issues.Count) { Reject ($Issues -join [Environment]::NewLine) }
    $script:Stage = '检查专用账号'
    $script:Help = '请检查 Windows 本地用户管理组件和组织账号策略，或以管理员身份重试。'
    $user = Find-Account $old
    if ($old -and !$user) { Reject '专用账号已被删除。请先撤销共享，再重新设置。' }
    if ($user -and !$user.Enabled) { Reject '专用账号已禁用。请检查 Windows 账号策略，或撤销后重新配置。' }
    $state = [pscustomobject]@{
        id=[Guid]::NewGuid().ToString('N'); rev=[Guid]::NewGuid().ToString('N')
        secret=''; sid=''; folders=$folders; ips=$Ips
    }
    if ($old) { $state.id=$old.id; $state.sid=$old.sid; $state.secret=$old.secret }
    else { $state.secret = Protect-Password (New-Password) }
    $tag = 'RBT-'+$state.id
    [void](Verify-Share $UserName $Catalog $tag)
    foreach ($f in $folders) { [void](Verify-Share $f.share $f.path $tag) }
    $script:Stage = '保存设置'
    $script:Help = '请检查系统盘的可用空间与 Program Files 的写入权限。'
    Create-Store
    [void][IO.Directory]::CreateDirectory($Catalog)
    $pending = $state.PSObject.Copy()
    Add-Member -InputObject $pending -MemberType NoteProperty -Name previous -Value $old
    Write-Data $Journal $pending
    try {
        $script:Stage = '创建本地账号'
        $script:Help = '请确认允许创建本地账号，且密码策略允许 16 位大小写字母和数字组合。'
        if (!$user) {
            $secure = ConvertTo-SecureString (Read-Password $state) -AsPlainText -Force
            $user = New-LocalUser -Name $UserName -Password $secure -PasswordNeverExpires -UserMayNotChangePassword -Description $tag
            $state.sid = $user.SID.Value
            $pending.sid = $state.sid
            Write-Data $Journal $pending
        }
        $script:Stage = '配置防火墙'
        $script:Help = '请在 Windows Defender 防火墙中检查本地子网的 TCP 445 入站权限，以及是否受组织策略限制。'
        $rule = Verify-Rule $state
        if (!$rule) {
            New-NetFirewallRule -Name ('ReelBridgeTV-'+$state.id) -DisplayName 'ReelBridgeTV (SMB)' -Description $tag -Direction Inbound -Profile Private -Action Allow -Protocol TCP -LocalPort 445 -RemoteAddress LocalSubnet -Program System | Out-Null
        } elseif ($rule.Enabled -ne 'True' -or $rule.Action -ne 'Allow') { Reject '专用防火墙规则已禁用或被更改，请在防火墙入站规则中核对 ReelBridgeTV (SMB)。' }
        $script:Stage = '授权共享目录'
        $script:Help = '请检查是否有修改 NTFS 权限的权限，或 Server 服务是否运行。'
        Set-FolderRead $Catalog $state.sid $true
        Add-Share $UserName $Catalog $tag
        foreach ($f in $folders) {
            $script:Stage = "授权 $($f.path)"
            Set-FolderRead $f.path $state.sid $true
            Add-Share $f.share $f.path $tag
        }
        $script:Stage = '更新目录清单'
        $script:Help = '请检查系统盘可用空间，确认设置文件未被其他进程占用。'
        Write-Data $Index (Get-Index $state)
        Write-Data $Settings $state
    } finally {
        try { Repair-Journal } catch { Reject '配置尚未完整清理。请检查原磁盘、共享和文件权限，关闭其他占用后重新保存或撤销。' }
    }
    return $state
}

function Reset-Secret($state) {
    if (!$state) { Reject '请先保存至少一个共享目录。' }
    $user = Find-Account $state
    if (!$user) { Reject '专用账号已删除。请先撤销后重新配置。' }
    $new = New-Password
    $before = Read-Password $state
    $state.rev = [Guid]::NewGuid().ToString("N")
    $state.secret = Protect-Password $new
    Set-LocalUser -SID $user.SID -Password (ConvertTo-SecureString $new -AsPlainText -Force)
    try { Write-Data $Settings $state } catch {
        Set-LocalUser -SID $user.SID -Password (ConvertTo-SecureString $before -AsPlainText -Force)
        throw
    }
}
function Diagnose($state) {
    Get-Network
    if (!$state) { $Issues.Add('尚未设置共享。添加媒体目录并保存，再在电视上填写连接信息。'); return }
    if ($Ips.Count -and !@($Ips | Where-Object { $_ -in $state.ips }).Count) {
        $Issues.Add('电脑 IP 已变化。请在电视设置中更新为当前局域网 IP，再次保存共享可更新地址记录。')
    }
    try {
        $user = Find-Account $state
        if (!$user -or !$user.Enabled) { $Issues.Add('专用账号不存在或已禁用，请撤销共享后重新配置。') }
    } catch { $Issues.Add('账号归属或权限异常，请在本地用户和组中检查 ReelBridgeTV。') }
    $rule = Verify-Rule $state
    if (!$rule -or $rule.Enabled -ne 'True' -or $rule.Action -ne 'Allow') {
        $Issues.Add('本机防火墙规则缺失或受限。请重新保存，检查 TCP 445 入站权限。')
    }
    $effective = Get-NetFirewallRule -Name ('ReelBridgeTV-'+$state.id) -PolicyStore ActiveStore -ErrorAction SilentlyContinue
    if ($rule -and (!$effective -or $effective.Enabled -ne 'True' -or $effective.Action -ne 'Allow')) {
        $Issues.Add('本机规则未生效，可能受组策略限制。请让管理员检查 Windows Defender 防火墙的专用网络策略。')
    }
    if (!(Get-NetTCPConnection -LocalPort 445 -State Listen -ErrorAction SilentlyContinue)) {
        $Issues.Add('电脑未监听 TCP 445，请检查 Server 服务及网卡的「Microsoft 网络的文件和打印机共享」。')
    }
    if (![IO.File]::Exists($Index)) { $Issues.Add('目录清单缺失，请重新保存共享。') }
    foreach ($f in (@([pscustomobject]@{share=$UserName;name='目录清单';path=$Catalog}) + @($state.folders))) {
        if (![IO.Directory]::Exists($f.path)) { $Issues.Add("找不到 $($f.name)，请检查盘符或重新挂载磁盘。"); continue }
        try {
            $share = Verify-Share $f.share $f.path ('RBT-'+$state.id)
            if (!$share) { $Issues.Add("$($f.name) 的共享已丢失，请重新保存。"); continue }
            $rights = @(Get-SmbShareAccess -Name $f.share)
            if ($rights.Count -ne 1 -or $rights[0].AccountName -ne "$env:COMPUTERNAME\$UserName" -or $rights[0].AccessRight -ne 'Read' -or $rights[0].AccessControlType -ne 'Allow') {
                $Issues.Add("$($f.name) 的共享权限已改变，请在计算机管理中核对只读权限。")
            }
            $acl = ([IO.DirectoryInfo]::new($f.path)).GetAccessControl('Access')
            $grants = @($acl.GetAccessRules($true,$false,[Security.Principal.SecurityIdentifier]) | Where-Object {
                $_.IdentityReference.Value -eq $state.sid -and $_.AccessControlType -eq 'Allow' -and
                ($_.FileSystemRights -band [Security.AccessControl.FileSystemRights]::ReadAndExecute) -eq [Security.AccessControl.FileSystemRights]::ReadAndExecute
            })
            if (!$grants.Count) { $Issues.Add("$($f.name) 缺少文件夹读取授权，请重新保存并检查该目录安全选项中的权限继承。") }
        } catch { $Issues.Add("$($f.name) 的共享路径或访问规则异常，请检查该文件夹的共享和安全属性。") }
    }
}
if ($DefinitionsOnly) { return }

$mutex = $null
$locked = $false
try {
    $principal = [Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent())
    if (!$principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { Reject '当前没有管理员权限。请以管理员身份重新打开并允许 Windows 权限请求。' }
    $mutex = [Threading.Mutex]::new($false,'Global\ReelBridgeTV-Setup-v1')
    try { $locked = $mutex.WaitOne(0) } catch [Threading.AbandonedMutexException] { $locked=$true }
    if (!$locked) { Reject '另一个设置窗口正在工作，请稍后再试。' }
    Add-Type -AssemblyName System.Security
    $script:Stage = '读取现有设置'
    $script:Help = '请检查 Program Files 下 ReelBridgeTV.Share 的读取权限以及设置文件完整性。'
    Verify-Store
    $current = Read-State $Settings
    if ($Request.op -notin @('load','check')) {
        if ([string]$Request.rev -ne [string]$current.rev) { Reject '共享配置已在其他窗口中改变，请重新打开设置工具，避免覆盖原有配置。' }
        Repair-Journal
        $current = Read-State $Settings
    } elseif ([IO.File]::Exists($Journal)) {
        $Issues.Add('上次保存中断。请在原磁盘连接后重新保存，或选择撤销共享。')
    }
    switch ($Request.op) {
        'load' {
            try { Get-Network } catch { $Issues.Add('无法读取网络配置，请检查文件共享服务、防火墙及网络管理服务。已有设置仍可查看。') }
        }
        'check' {
            $Stage = '诊断连接'
            $Help = '请检查 Windows 的网络管理服务、Server 服务、文件共享与防火墙策略。'
            Diagnose $current
        }
        'save' { $current = Save-Config $current $Request.paths }
        'reset' {
            $Stage='重置密码'
            $Help='请检查本地安全策略的密码长度、复杂度和最短使用期限。'
            Reset-Secret $current
        }
        'remove' {
            $Stage='撤销共享'
            $Help='请检查磁盘是否在线，以及共享与专用账号是否仍归本工具管理。可修复后再次撤销。'
            Clear-Config $current $null
            [IO.File]::Delete($Settings)
            foreach ($file in $Settings,$Index,$Journal) {
                foreach ($suffix in '.tmp','.bak') { [IO.File]::Delete($file+$suffix) }
            }
            foreach ($dir in $Catalog,$Root) {
                if ([IO.Directory]::Exists($dir) -and [IO.Directory]::GetFileSystemEntries($dir).Length -eq 0) { [IO.Directory]::Delete($dir,$false) }
            }
            $current=$null
        }
        default { Reject '无法识别操作，请重新打开应用。' }
    }
    $password=''
    if ($current) {
        try { $password=Read-Password $current } catch {
            $Issues.Add('无法在当前电脑解密原密码。请撤销共享并重新设置，切勿将本机配置文件复制到其他电脑。')
        }
    }
    $outcome = [ordered]@{ok=$true;rev=[string]$current.rev;ips=$Ips;password=$password;folders=$current.folders;issues=$Issues.ToArray()}
} catch {
    $message = $_.Exception.Message
    if ($message.StartsWith('RBT|')) { $message = $message.Substring(4) }
    else { $message = "$Stage 失败（$($_.Exception.HResult)）。$Help" }
    $outcome = @{ok=$false;error=$message}
} finally {
    if ($locked) { $mutex.ReleaseMutex() }
    if ($mutex) { $mutex.Dispose() }
}
[Console]::WriteLine((ConvertTo-Json -InputObject $outcome -Depth 8 -Compress))
