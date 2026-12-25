param(
    [int]$Port = 18082,
    [string]$BindHost = '127.0.0.1',
    [Nullable[double]]$GracefulShutdownTimeout = $null
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$pythonPath = Join-Path $projectRoot '.cache/python-backend-venv/Scripts/python.exe'
if (-not (Test-Path -LiteralPath $pythonPath)) {
    throw '请先按 server-python/README.md 创建虚拟环境并安装依赖。'
}

# 防止 Windows PowerShell 5.1 收到 CTRL_BREAK_EVENT/CTRL_C_EVENT 时进入 [DBG] 调试提示或误返回退出码 5，
# 将停机信号交给子进程 Python 受控入口处理并忠实透传其真实退出码。
if (-not ('PlatformCtrlHandler' -as [type])) {
    Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class PlatformCtrlHandler {
    public delegate bool HandlerRoutine(uint ctrlType);
    [DllImport("kernel32.dll", SetLastError = true)]
    public static extern bool SetConsoleCtrlHandler(HandlerRoutine handler, bool add);
    private static readonly HandlerRoutine _keep = new HandlerRoutine(OnCtrl);
    private static bool OnCtrl(uint ctrlType) { return ctrlType == 0 || ctrlType == 1; }
    public static void Install() { SetConsoleCtrlHandler(_keep, true); }
    public static void Uninstall() { SetConsoleCtrlHandler(_keep, false); }
}
"@
}

$runnerPath = Join-Path $PSScriptRoot 'service/uvicorn_runner.py'
$runnerArgs = @(
    $runnerPath,
    '--app', 'main:create_app',
    '--factory',
    '--app-dir', $PSScriptRoot,
    '--host', $BindHost,
    '--port', "$Port",
    '--no-access-log'
)
if ($null -ne $GracefulShutdownTimeout) {
    $runnerArgs += @('--timeout-graceful-shutdown', "$GracefulShutdownTimeout")
}

[PlatformCtrlHandler]::Install()
try {
    & $pythonPath @runnerArgs
    $exitCode = $LASTEXITCODE
} finally {
    [PlatformCtrlHandler]::Uninstall()
}
exit $exitCode