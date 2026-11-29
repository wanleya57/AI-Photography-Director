# 创建 ASCII 临时目录 junction：D:\pdtmp -> <工作区>\.tmp
# 背景：C:\Users\<name>\AppData\Local\Temp 在本机不可写，而 gradle.properties 里的
# -Djava.io.tmpdir 会被按 ISO-8859-1 读取，不能直接写中文路径。
# 普通用户即可创建 junction，不需要管理员权限。

$workspace = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$target = Join-Path $workspace '.tmp'
$link = 'D:\pdtmp'

if (-not (Test-Path $target)) { New-Item -ItemType Directory -Path $target | Out-Null }

if (Test-Path $link) {
    Write-Host "已存在：$link"
} else {
    New-Item -ItemType Junction -Path $link -Target $target | Out-Null
    Write-Host "已创建：$link -> $target"
}
New-Item -ItemType Directory -Path (Join-Path $link 'jvm') -Force | Out-Null
Write-Host "OK"
