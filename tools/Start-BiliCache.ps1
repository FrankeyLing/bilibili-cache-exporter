[CmdletBinding()]
param(
    [string]$Serial,
    [string]$AdbPath = 'adb'
)
$ErrorActionPreference = 'Stop'
$expected = '1ec48449d2f0dafa52b153b4304663395ce0222c25722be29f3bb4254b8d040e'
$adb = (Get-Command -Name $AdbPath -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
$rows = @(& $adb devices -l | Where-Object { $_ -match '^\S+\s+device\s' })
if ($LASTEXITCODE -ne 0 -or !$rows.Count) {
    throw '没有已授权的安卓设备。请连接手机并确认调试授权。'
}
if (!$Serial) {
    $index = 0
    if ($rows.Count -gt 1) {
        for ($i = 0; $i -lt $rows.Count; $i++) { Write-Host "[$($i+1)] $($rows[$i])" }
        $answer = Read-Host '请选择要使用的设备编号'
        if ($answer -notmatch '^[1-9]\d*$' -or [int]$answer -gt $rows.Count) { throw '设备编号无效。' }
        $index = [int]$answer - 1
    }
    $Serial = ($rows[$index] -split '\s+')[0]
}
if (@($rows | Where-Object { ($_ -split '\s+')[0] -ceq $Serial }).Count -ne 1) {
    throw '所选设备未连接或未授权。'
}

function Invoke-BiliDeviceCommand([string]$Command) {
    $lines = & $adb -s $Serial shell $Command
    if ($LASTEXITCODE -ne 0) { throw "手机未能执行命令。$lines" }
    return ($lines -join "`n").Trim()
}

if ((Invoke-BiliDeviceCommand 'am get-current-user') -ne '0') { throw '请切换到手机的主用户。' }
$installed = Invoke-BiliDeviceCommand 'cmd package path --user 0 com.frankey.bilicache'
if ($installed -cnotmatch '^package:(/data/app/[a-zA-Z0-9_~./=-]+/base\.apk)$') {
    throw '找不到应用，请先安装同一发布页中的安装包。'
}
$file = $Matches[1]
$hash = Invoke-BiliDeviceCommand "sha256sum '$file'"
if (($hash -split '\s+')[0] -ne $expected) { throw '手机上的安装包与启动脚本不匹配，请使用同一发布页的两个文件。' }

function Test-BiliReader {
    $processes = Invoke-BiliDeviceCommand "ps -A -o UID,NAME | grep 'bilicache.reader' || true"
    return $processes -match '(?m)^\s*2000\s+bilicache\.reader\s*$'
}
if (!(Test-BiliReader)) {
    $null = Invoke-BiliDeviceCommand "CLASSPATH='$file' nohup setsid /system/bin/app_process /system/bin --nice-name=bilicache.reader com.frankey.bilicache.CacheReader </dev/null >/dev/null 2>&1 &"
    Start-Sleep -Milliseconds 1250
}
if (!(Test-BiliReader)) { throw '只读助手未能启动，请检查手机是否允许调试。' }
$null = Invoke-BiliDeviceCommand 'am start -W --activity-single-top -n com.frankey.bilicache/.MainActivity'
Write-Host '只读助手已在手机上运行。如果应用已选择其他目录，请从右上角菜单选择“使用只读助手扫描”。看到缓存列表后可以断开电脑。'
