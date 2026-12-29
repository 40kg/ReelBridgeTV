# No system changes: all account, share, permission and network operations are test doubles.
$ErrorActionPreference='Stop'
$scriptPath = Join-Path $PSScriptRoot '..\Sharing.ps1'
$scriptText = [IO.File]::ReadAllText($scriptPath, [Text.Encoding]::UTF8)
. ([ScriptBlock]::Create($scriptText)) -DefinitionsOnly
Add-Type -AssemblyName System.Security
$checks = 0
function Assert-True([bool]$condition,[string]$detail) {
    if (!$condition) { throw "Failed: $detail" }
    $script:checks++
}
function Assert-Rejected([scriptblock]$block,[string]$detail) {
    $failed = $false
    try { & $block } catch { $failed = $true }
    Assert-True $failed $detail
}

for ($i=0; $i -lt 25; $i++) {
    $p = New-Password
    Assert-True ($p.Length -eq 16 -and $p -cmatch '[A-Z]' -and $p -cmatch '[a-z]' -and $p -match '[0-9]') "password policy"
    Assert-True ($p -ceq (Read-Password @{secret=(Protect-Password $p)})) "encrypted settings round trip"
}
Assert-Rejected { Check-LocalPath '\\host\share' } 'reject UNC'
Assert-Rejected { Check-LocalPath 'C:\' } 'reject root'
Assert-Rejected { Check-LocalPath 'C:\media\..\user' } 'reject relative segment'
foreach ($invalid in @('123', ('x' * 129), ' 12345678', '12345678 ', "abc`ndefgh", "abc`0defgh")) {
    Assert-Rejected { Check-Password $invalid } 'reject invalid custom password'
}
Check-Password ('x' * 128)
Check-Password '1234 567'
Check-Password ''

# Everything below is redirected into a new test directory. No real system mutation is permitted.
$Root = [IO.Path]::Combine($PSScriptRoot,'obj',[Guid]::NewGuid().ToString('N'))
$Catalog = [IO.Path]::Combine($Root,'Catalog')
$Index = [IO.Path]::Combine($Catalog,'index.json')
$Settings = [IO.Path]::Combine($Root,'settings.json')
$Journal = [IO.Path]::Combine($Root,'pending.json')
$Shares=@{}
$Acls=@{}
$Rules=@{}
$FakeUser=$null
$FakePassword=$null
$RejectPassword=$false
$PasswordWrites=0
$ForceFailure=''
$NetworkMode='ok'
function Check-LocalPath($path) { return $path }
function Create-Store { [void][IO.Directory]::CreateDirectory($Root) }
function Set-FolderRead($path,$sid,$grant) {
    if ($grant) { $Acls[$path]=$sid }
    else { $Acls.Remove($path) }
}
function Get-LocalUser { return $FakeUser }
function New-LocalUser($Name,$Password,[switch]$PasswordNeverExpires,[switch]$UserMayNotChangePassword,$Description) {
    if ($RejectPassword) { throw 'Simulated password policy' }
    $script:FakePassword = [pscredential]::new('mock',$Password).GetNetworkCredential().Password
    $script:FakeUser = [pscustomobject]@{Name=$Name; Description=$Description; SID=[pscustomobject]@{Value='testSID'}; Enabled=$true }
    return $FakeUser
}
function Remove-LocalUser($SID) { $script:FakeUser=$null }
function Set-LocalUser($SID,$Password) {
    if ($RejectPassword) { throw 'Simulated password policy' }
    $script:FakePassword = [pscredential]::new('mock',$Password).GetNetworkCredential().Password
    $script:PasswordWrites++
    $script:ResetPerformed=$true
}
function Get-SmbShare { return $Shares.Values }
function New-SmbShare($Name,$Path,$Description,$ReadAccess,$CachingMode,$FolderEnumerationMode) {
    if ($Path -eq $ForceFailure) { throw "Simulated share failure" }
    $Shares[$Name] = [pscustomobject]@{ Name=$Name; Path=$Path; Description=$Description; ReadAccess=$ReadAccess }
}
function Get-SmbShareAccess($Name) { return [pscustomobject]@{AccessControlType='Allow'; AccountName=$Shares[$Name].ReadAccess; AccessRight='Read'} }
function Remove-SmbShare($Name,[switch]$Force) {
    if ($FailCleanup) { throw 'Simulated share cleanup failure' }
    $Shares.Remove($Name)
}
function Get-NetFirewallRule($PolicyStore,$Name,$ErrorAction) { return $Rules[$Name] }
function New-NetFirewallRule($Name,$DisplayName,$Description,$Direction,$Profile,$Action,$Protocol,$LocalPort,$RemoteAddress,$Program) {
    if ($Profile -ne 'Private' -or $RemoteAddress -ne 'LocalSubnet' -or $LocalPort -ne 445 -or $Program -ne 'System') { throw 'Unexpected firewall scope' }
    $Rules[$Name]=[pscustomobject]@{Enabled='True'; Description=$Description;Action=$Action}
}
function Remove-NetFirewallRule($Name) { $Rules.Remove($Name) }
$Switches = [Collections.Generic.List[string]]::new()
$OtherAdapter = ''
$ProfileName = 'Mock Wi-Fi'
$Hardware = $true
$LinkUp = $true
$Moved = $false
$ChangeBeforeSwitch = $false
$ProfileQueries = 0
$FailCleanup=$false
$FailRestore=$false
function Get-NetConnectionProfile {
    $script:ProfileQueries++
    if ($ChangeBeforeSwitch -and $ProfileQueries -gt 1) { $script:ProfileName = 'Changed' }
    if ($NetworkMode) {
        [pscustomobject]@{NetworkCategory=$NetworkMode; InterfaceIndex=1; Name=$ProfileName; InterfaceAlias='Ethernet'; InstanceID='adapter-1'}
    }
    if ($OtherAdapter) {
        $category = if ($OtherAdapter -like 'Private*') {'Private'} else {'Public'}
        [pscustomobject]@{NetworkCategory=$category; InterfaceIndex=2; Name='Other'; InterfaceAlias='VPN'; InstanceID='adapter-2'}
    }
}
function Get-NetAdapter($InterfaceIndex) {
    if ($InterfaceIndex -eq 2 -and $OtherAdapter -eq 'Missing') {
        Write-Error -Message 'Simulated missing adapter' -ErrorId 'CmdletizationQuery_NotFound_InterfaceIndex' -ErrorAction Stop
    }
    if ($InterfaceIndex -eq 2 -and $OtherAdapter -eq 'ReadError') { throw 'Unknown adapter state' }
    $virtual = ($InterfaceIndex -eq 2 -and $OtherAdapter -like '*Virtual')
    [pscustomobject]@{HardwareInterface=$Hardware -and !$virtual; Virtual=$virtual; Status=if ($LinkUp) {'Up'} else {'Down'}}
}
function Set-NetConnectionProfile($InputObject,$NetworkCategory) {
    if ($FailRestore -and $NetworkCategory -eq 'Public') { throw 'Simulated rollback failure' }
    if ($InputObject.InterfaceIndex -ne 1 -or $InputObject.InstanceID -ne 'adapter-1') { throw 'Wrong connection' }
    $Switches.Add($NetworkCategory)
    $script:NetworkMode=$NetworkCategory
    if ($Moved) { $script:ProfileName = 'Other Wi-Fi' }
}
$ServiceReady=$true
$Enabled=$true
$Ip='192.168.1.99'
function Get-NetIPAddress($InterfaceIndex) {
    $address = if ($InterfaceIndex -eq 2) {'172.23.42.1'} else {$Ip}
    [pscustomobject]@{AddressState='Preferred'; IPAddress=$address; SkipAsSource=$false}
}
function Get-Service { if ($ServiceReady) { [pscustomobject]@{ Status='Running' } } else { [pscustomobject]@{ Status='Stopped' } } }
function Get-SmbServerConfiguration { [pscustomobject]@{ EnableSMB2Protocol=$Enabled } }
function Get-NetTCPConnection { $true }

$NetworkMode=''
Get-PrivateAddresses
Assert-True ($Network -eq 'offline' -and !$Ips.Count -and $Issues.Count -eq 1 -and $Issues[0].Contains('联网')) 'offline preview'
$Issues.Clear()
$NetworkMode='Public'
Assert-Rejected { Save-Config $null @('D:\Video') } 'refuse public network'
Assert-True ($Network -eq 'public' -and $Issues.Count -gt 0) 'explain network category'
$Issues.Clear()
$OtherAdapter='Virtual'
Get-PrivateAddresses
$consent = $HomeChoice | ConvertTo-Json | ConvertFrom-Json
Assert-True ($consent.id -eq 'adapter-1' -and $consent.index -eq 1 -and $consent.ip -eq $Ip -and $consent.alias -eq 'Ethernet' -and $consent.name -eq $ProfileName) 'one physical plus one virtual'
Assert-True (!$Switches.Count -and $NetworkMode -eq 'Public') 'preview and save without consent never switch'
$Issues.Clear()
$OtherAdapter='PrivateVirtual'
Get-PrivateAddresses
Assert-True ($Ips.Count -eq 0 -and $HomeChoice.index -eq 1 -and $Network -eq 'public') 'private virtual adapter cannot hide a physical public candidate'
$Issues.Clear()
$NetworkMode='Private'
Get-PrivateAddresses
Assert-True ($Ips.Count -eq 1 -and $Ips[0] -eq $Ip -and $null -eq $HomeChoice) 'private physical address preferred to private VPN'
$NetworkMode='Public'
$OtherAdapter='PrivatePhysical'
Get-PrivateAddresses
Assert-True ($Ips.Count -eq 1 -and $Ips[0] -eq '172.23.42.1' -and $null -eq $HomeChoice) 'active physical private adapter disables public offer'
$OtherAdapter='Missing'
Get-PrivateAddresses
Assert-True ($HomeChoice.index -eq 1) 'disappeared secondary adapter ignored'
$Issues.Clear()
$OtherAdapter='ReadError'
Assert-Rejected { Save-Config $null @('D:\Video') '' $consent } 'ambiguous adapter state prevents change'
Assert-True (!$HomeChoice -and !$Switches.Count) 'failed enumeration cannot leave a stale choice'
$OtherAdapter='Virtual'
foreach ($field in 'name','alias','id','ip','index') {
    $wrong = $consent.PSObject.Copy()
    $wrong.$field = if ($field -eq 'index') {2} else {'changed'}
    Assert-Rejected { Save-Config $null @('D:\Video') '' $wrong } "stale $field"
}
Assert-Rejected { Save-Config $null @('D:\Video') '' $true } 'boolean consent rejected'
$OtherAdapter='Physical'
Assert-Rejected { Save-Config $null @('D:\Video') '' $consent } 'ambiguous connection'
Assert-True ($null -eq $HomeChoice) 'no offer for multiple physical connections'
$OtherAdapter='Virtual'
$Hardware=$false
Assert-Rejected { Save-Config $null @('D:\Video') '' $consent } 'non-hardware rejected'
$Hardware=$true
$LinkUp=$false
Assert-Rejected { Save-Config $null @('D:\Video') '' $consent } 'stale disconnected adapter rejected'
$LinkUp=$true
$Ip='203.0.113.7'
Assert-Rejected { Save-Config $null @('D:\Video') '' $consent } 'external address rejected'
$Ip='192.168.1.99'
$ServiceReady=$false
Assert-Rejected { Save-Config $null @('D:\Video') '' $consent } 'service prerequisites before network changes'
$Issues.Clear()
$ServiceReady=$true
Assert-True (!$Switches.Count -and !$FakeUser -and !$Shares.Count) 'stale requests do not change the system'
$ProfileQueries=0
$ChangeBeforeSwitch=$true
Assert-Rejected { Save-Config $null @('D:\Video') '' $consent } 'network changed during account setup'
Assert-True (!$Switches.Count -and !$FakeUser -and !$Shares.Count) 'recheck immediately before switch'
$ChangeBeforeSwitch=$false
$ProfileName='Mock Wi-Fi'
$ForceFailure='D:\Video'
Assert-Rejected { Save-Config $null @('D:\Video') '' $consent } 'share fails after switch'
Assert-True (($Switches -join ',') -eq 'Private,Public' -and $NetworkMode -eq 'Public') 'same network restored'
$Switches.Clear()
$FailRestore=$true
$FailCleanup=$true
$reason=''
try { Save-Config $null @('D:\Video') '' $consent | Out-Null } catch { $reason=$_.Exception.Message }
Assert-True ($reason.Contains('公用') -and $reason.Contains('尚未完整清理')) 'retain both warnings on cleanup and network rollback failure'
$FailRestore=$false
$FailCleanup=$false
Repair-Journal
Assert-True (($Switches -join ',') -eq 'Private' -and $NetworkMode -eq 'Private') 'recovery does not change network type'
$NetworkMode='Public'
$ForceFailure=''
$Switches.Clear()
$Moved=$true
Assert-Rejected { Save-Config $null @('D:\Video') '' $consent } 'changed connection after switching'
Assert-True (($Switches -join ',') -eq 'Private') 'avoid rollback onto a different connection'
$Moved=$false
$NetworkMode='Public'
$ProfileName='Mock Wi-Fi'
$Switches.Clear()
$OtherAdapter='PrivateVirtual'
$state = Save-Config $null @('D:\Video') '' $consent
Assert-True (($Switches -join ',') -eq 'Private' -and $NetworkMode -eq 'Private' -and $Network -eq 'private') 'confirmed physical network changed once'
Assert-True ($Ips[0] -eq $Ip -and $state.ips[0] -eq $Ip -and $null -eq $HomeChoice) 'correct address after successful switch'
Assert-True (![IO.File]::ReadAllText($Index).Contains('adapter-1') -and ![IO.File]::ReadAllText($Settings).Contains('adapter-1')) 'no stored consent'
Assert-Rejected { Save-Config $state @('D:\Video') '' $consent } 'cannot replay on an already private network'
Assert-True ($Switches.Count -eq 1 -and $null -eq $HomeChoice) 'no offer with active private network'
Clear-Config $state $null
[IO.File]::Delete($Settings)
$OtherAdapter=''
$NetworkMode='Private'
foreach ($Ip in '10.0.0.1','172.16.0.2','172.31.1.2','192.168.10.10') {
    Get-PrivateAddresses
    Assert-True ($Network -eq 'private' -and $Ips.Count -eq 1 -and $Ips[0] -eq $Ip -and !$Issues.Count) 'private address range'
}
foreach ($Ip in '172.15.0.2','172.32.0.1','192.169.10.1','169.254.1.1','127.0.0.1','203.0.113.10') {
    Get-PrivateAddresses
    Assert-True ($Network -eq 'no-ip' -and !$Ips.Count -and $Issues.Count -eq 1) 'no external, loopback or link local addresses'
    $Issues.Clear()
}
$Ip='192.168.1.99'
$ServiceReady=$false
Assert-Rejected { Save-Config $null @('D:\Video') } 'service offline'
Assert-True ($Issues[0] -match 'LanmanServer') 'service diagnostic'
$Issues.Clear()
$ServiceReady=$true
$Enabled=$false
Assert-Rejected { Save-Config $null @('D:\Video') } 'SMB disabled'
Assert-True ($Issues[0] -match 'SMB 2/3') 'SMB diagnostic'
$Issues.Clear()
$Enabled=$true
Assert-Rejected { New-Folders @('D:\Movies','D:\Movies\Nested') $null } 'reject overlapping paths'
Assert-Rejected { New-Folders @('D:\Video','D:\VIDEO') $null } 'reject duplicates'
$FakeUser=[pscustomobject]@{Name='ReelBridgeTV'; Description='not owned'}
Assert-Rejected { Save-Config $null @('D:\Video') } 'account conflict'
$FakeUser=$null
$Shares['ReelBridgeTV']=[pscustomobject]@{Name='ReelBridgeTV';Description='not owned'; Path='D:\Existing'}
Assert-Rejected { Save-Config $null @('D:\Video') } 'share conflict'
Assert-True ($Shares['ReelBridgeTV'].Path -eq 'D:\Existing') 'existing share untouched'
$Shares.Clear()
$ForceFailure='D:\Video'
Assert-Rejected { Save-Config $null @('D:\Video') } 'failure midway'
Assert-True (!$FakeUser -and !$Shares.Count -and !$Rules.Count -and !$Acls.Count) 'rollback all owned resources'
$ForceFailure=''
$old = Save-Config $null @('D:\电影','E:\电影')
Assert-True ($FakePassword.Length -eq 16 -and $FakePassword -ceq (Read-Password $old)) 'automatic password on first save'
Assert-True ($Shares.Count -eq 3 -and $Rules.Count -eq 1 -and $Acls.Count -eq 3) 'first save'
Assert-True ($old.ips[0] -eq '192.168.1.99') 'address in state'
$catalogJson = [IO.File]::ReadAllText($Index)
$manifest=ConvertFrom-Json -InputObject $catalogJson
Assert-True (([IO.File]::ReadAllBytes($Index))[0] -eq 123) 'index uses UTF-8 without BOM'
Assert-True ($manifest.version -eq 1 -and $manifest.folders.Count -eq 2) 'index version'
Assert-True ($manifest.folders[0].name -eq '电影' -and $manifest.folders[1].name -eq '电影 (2)') 'disambiguation'
Assert-True ($manifest.folders[0].share -match '^RBT_[0-9a-f]{32}$') 'share format'
Assert-True ($catalogJson -notmatch 'secret|password|path|D:|E:') 'no credential or local path in public manifest'
Assert-True (![IO.File]::ReadAllText($Settings).Contains((Read-Password $old))) 'no clear text on disk'
$again = Save-Config (Read-State $Settings) @('D:\电影','E:\电影')
Assert-True ($Shares.Count -eq 3 -and $again.secret -eq $old.secret -and $again.folders[0].share -eq $old.folders[0].share) 'idempotence'
$ForceFailure='C:\Bad'
Assert-Rejected { Save-Config $again @('C:\Bad') } 'failed replacement'
Assert-True ($Shares.Count -eq 3 -and $Acls.Count -eq 3 -and [IO.File]::ReadAllText($Index) -eq $catalogJson) 'failed update preserves old configuration'
$new = Save-Config (Read-State $Settings) @('D:\电影')
Assert-True ($Shares.Count -eq 2 -and !$Shares.ContainsKey($old.folders[1].share) -and !$Acls.ContainsKey('E:\电影')) 'removed directory inaccessible'
Assert-True ((ConvertFrom-Json -InputObject ([IO.File]::ReadAllText($Index))).folders -is [array]) 'one folder still an array'
$Ip='192.168.1.22'
Diagnose $new
Assert-True (@($Issues | Where-Object { $_ -match 'IP' }).Count -eq 1) 'changed IP diagnostic'
$Issues.Clear()
# Simulate an interrupted update that has not reached the settings commit.
$interrupted = Read-State $Settings
$interrupted.rev = [Guid]::NewGuid().ToString('N')
$interrupted.folders += [pscustomobject]@{path='F:\Pending';share='RBT_pending'; name='Pending'}
$Acls['F:\Pending']=$interrupted.sid
Add-Share 'RBT_pending' 'F:\Pending' ('RBT-'+$interrupted.id)
Write-Data $Journal $interrupted
Write-Data $Index (Get-Index $interrupted)
Repair-Journal
Assert-True (!$Shares.ContainsKey('RBT_pending') -and !$Acls.ContainsKey('F:\Pending')) 'clear interrupted additions'
Assert-True ($Shares.Count -eq 2 -and !(Test-Path -LiteralPath $Journal)) 'preserve committed configuration'
Assert-True ((ConvertFrom-Json -InputObject ([IO.File]::ReadAllText($Index))).folders.Count -eq 1) 'restore committed index'
Reset-Secret $new
Assert-True ($ResetPerformed -and $new.secret -ne $old.secret) 'password reset'
Clear-Config $new $null
Assert-True (!$FakeUser -and !$Shares.Count -and !$Rules.Count -and !$Acls.Count) 'revoke'
[IO.File]::Delete($Settings)

# The user can choose a password without a TV, or keep the current secret on a later save.
$first = '测试 ' + (New-Password) + '!$"'
$second = '0123'
$RejectPassword=$true
Assert-Rejected { Save-Config $null @('D:\A') $first } 'password policy on first save'
Assert-True (!$FakeUser -and !$Shares.Count -and !$Rules.Count -and !$Acls.Count) 'clean failed first save'
$RejectPassword=$false
$old = Save-Config $null @('D:\A') $first
Assert-True ($FakePassword -ceq $first -and (Read-Password (Read-State $Settings)) -ceq $first) 'custom creation and DPAPI'
Assert-True (![IO.File]::ReadAllText($Settings).Contains($first) -and ![IO.File]::ReadAllText($Index).Contains($first)) 'no plaintext in store or manifest'
$writes=$PasswordWrites
$old = Save-Config $old @('D:\A') $first
$old = Save-Config $old @('D:\A') ''
Assert-True ($FakePassword -ceq $first -and $PasswordWrites -eq $writes) 'unchanged and empty passwords preserved'
$ForceFailure='D:\B'
Assert-Rejected { Save-Config $old @('D:\B') $second } 'share failure before password write'
Assert-True ($FakePassword -ceq $first -and $PasswordWrites -eq $writes) 'share failure leaves password unchanged'
$ForceFailure=''
$RejectPassword=$true
Assert-Rejected { Save-Config $old @('D:\A','D:\B') $second } 'password policy on changed directories'
Assert-Rejected { Reset-Secret $old $second } 'password policy on reset'
Assert-True ($FakePassword -ceq $first -and !(Test-Path -LiteralPath $Journal)) 'failed change keeps old password and closes journal'
Assert-True ($Shares.Count -eq 2 -and !$Acls.ContainsKey('D:\B') -and (Read-State $Settings).rev -eq $old.rev) 'revert added folders on rejection'
$RejectPassword=$false

# Lock the settings file against replacement after Windows accepts the new password.
$lock = [IO.File]::Open($Settings,'Open','Read','Read')
try {
    Assert-Rejected { Save-Config $old @('D:\B') $second } 'settings write failure'
    Assert-Rejected { Reset-Secret $old $second } 'password-only write failure'
} finally { $lock.Dispose() }
Assert-True ($PasswordWrites -eq ($writes+4) -and $FakePassword -ceq $first) 'restore password after settings write failed'
Assert-True ((Read-Password $old) -ceq $first -and !(Test-Path -LiteralPath $Journal)) 'old settings intact'
Assert-True ($Shares.Count -eq 2 -and $Acls.ContainsKey('D:\A') -and !$Acls.ContainsKey('D:\B')) 'old shares intact'
$changed = Save-Config $old @('D:\B') $second
Assert-True ($FakePassword -ceq $second -and (Read-Password (Read-State $Settings)) -ceq $second) 'password and folder commit together'
Assert-True ($Acls.ContainsKey('D:\B') -and !$Acls.ContainsKey('D:\A')) 'directory change committed'
$NetworkMode=''
$ServiceReady=$false
Reset-Secret $changed $first
Assert-True ($FakePassword -ceq $first -and (Read-Password (Read-State $Settings)) -ceq $first) 'offline password-only update'
Assert-True ($Acls.ContainsKey('D:\B') -and $Shares.Count -eq 2) 'offline password-only update preserves shares'
Reset-Secret $changed $second
Assert-True ($FakePassword -ceq '0123' -and (Read-Password (Read-State $Settings)) -ceq '0123') 'four-digit password update preserves leading zero'
Clear-Config $changed $null
[IO.File]::Delete($Settings)
$NetworkMode='Private'
$ServiceReady=$true
$pinState = Save-Config $null @('D:\A') '0123'
Assert-True ($FakePassword -ceq '0123' -and (Read-Password (Read-State $Settings)) -ceq '0123') 'four-digit password on first setup'
Clear-Config $pinState $null
[IO.File]::Delete($Settings)
[IO.Directory]::Delete($Catalog,$false)
[IO.Directory]::Delete($Root,$false)
Write-Host "OK $checks independent checks"
