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
    $script:FakeUser = [pscustomobject]@{Name=$Name; Description=$Description; SID=[pscustomobject]@{Value='testSID'}; Enabled=$true }
    return $FakeUser
}
function Remove-LocalUser($SID) { $script:FakeUser=$null }
function Set-LocalUser($SID,$Password) { $script:ResetPerformed=$true }
function Get-SmbShare { return $Shares.Values }
function New-SmbShare($Name,$Path,$Description,$ReadAccess,$CachingMode,$FolderEnumerationMode) {
    if ($Path -eq $ForceFailure) { throw "Simulated share failure" }
    $Shares[$Name] = [pscustomobject]@{ Name=$Name; Path=$Path; Description=$Description; ReadAccess=$ReadAccess }
}
function Get-SmbShareAccess($Name) { return [pscustomobject]@{AccessControlType='Allow'; AccountName=$Shares[$Name].ReadAccess; AccessRight='Read'} }
function Remove-SmbShare($Name,[switch]$Force) { $Shares.Remove($Name) }
function Get-NetFirewallRule($PolicyStore,$Name,$ErrorAction) { return $Rules[$Name] }
function New-NetFirewallRule($Name,$DisplayName,$Description,$Direction,$Profile,$Action,$Protocol,$LocalPort,$RemoteAddress,$Program) {
    if ($Profile -ne 'Private' -or $RemoteAddress -ne 'LocalSubnet' -or $LocalPort -ne 445 -or $Program -ne 'System') { throw 'Unexpected firewall scope' }
    $Rules[$Name]=[pscustomobject]@{Enabled='True'; Description=$Description;Action=$Action}
}
function Remove-NetFirewallRule($Name) { $Rules.Remove($Name) }
function Get-NetConnectionProfile { [pscustomobject]@{NetworkCategory=$NetworkMode; InterfaceIndex=1} }
$ServiceReady=$true
$Enabled=$true
$Ip='192.168.1.99'
function Get-NetIPAddress { [pscustomobject]@{AddressState='Preferred'; IPAddress=$Ip; SkipAsSource=$false} }
function Get-Service { if ($ServiceReady) { [pscustomobject]@{ Status='Running' } } else { [pscustomobject]@{ Status='Stopped' } } }
function Get-SmbServerConfiguration { [pscustomobject]@{ EnableSMB2Protocol=$Enabled } }
function Get-NetTCPConnection { $true }

$NetworkMode='Public'
Assert-Rejected { Save-Config $null @('D:\Video') } 'refuse public network'
Assert-True ($Issues.Count -gt 0) 'explain network category'
$Issues.Clear()
$NetworkMode='Private'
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
[IO.Directory]::Delete($Catalog,$false)
[IO.Directory]::Delete($Root,$false)
Write-Host "OK $checks independent checks"
