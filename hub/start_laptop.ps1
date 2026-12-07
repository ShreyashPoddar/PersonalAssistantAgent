# Start PAA's laptop model + hub (Windows). Everything stays on this laptop and your own Tailscale devices.
#   powershell -ExecutionPolicy Bypass -File hub\start_laptop.ps1 [-Lora <adapter.gguf> | -NoLora]
# Model server: llama.cpp on 127.0.0.1:8081 only (not reachable from the network). Hub: HTTPS on <tailscale ip>:8765
# with the pairing token + pinned certificate; it is the only thing the phone talks to.
# By default the newest PAA-trained adapter in %USERPROFILE%\paa-llm\lora\ is used (Gemma 4 12B + LoRA).
# It keeps both running: a model server or hub that dies is started again. While a Steam game runs (anything under
# ...\steamapps\common\) the model server is paused so the game gets the GPU, and it comes back when the game closes.
# The newest launcher wins: starting it again stops an older one. -Once = old behaviour (no restarts, no game pause).
# -GameCheck only prints whether a game is running.
# -TestLora <adapter.gguf>[,<adapter2.gguf>,...]: also load candidate adapters as ids 1, 2, ... at scale 0 (live traffic
# keeps id 0 at scale 1), so train/eval_real.py --lora-adapters 0:0,1:1 (then 0:0,2:1, ...) scores each without taking
# the hub down.
param(
    [string]$LlamaDir = "$env:USERPROFILE\paa-llm\llama.cpp",
    [string]$Model = "$env:USERPROFILE\paa-llm\models\gemma-4-12b-it-qat-q4_0.gguf",
    [string]$Lora = "",
    [switch]$NoLora,
    [switch]$Once,
    [switch]$GameCheck,
    [string]$TestLora = ""
)
function Test-GameRunning {
    # the model server died twice under a Steam game on 2026-12-05 (12 GB GPU shared)
    [bool](Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
        Where-Object { $_.ExecutablePath -and $_.ExecutablePath -match '\\steamapps\\common\\' } | Select-Object -First 1)
}
if ($GameCheck) { if (Test-GameRunning) { "game running" } else { "no game" }; exit 0 }
# one launcher at a time: two would keep restarting each other's model server
Get-CimInstance Win32_Process -Filter "name='powershell.exe' or name='pwsh.exe'" |
    Where-Object { $_.ProcessId -ne $PID -and $_.CommandLine -match '-File\s+"?[^"]*start_laptop\.ps1' -and $_.CommandLine -notmatch '-GameCheck' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
if (-not $Lora -and -not $NoLora) {
    $newest = Get-ChildItem "$env:USERPROFILE\paa-llm\lora" -Recurse -Filter paa-lora.gguf -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($newest) { $Lora = $newest.FullName }
}
# -np 2 + 8-bit KV cache: fastest when several PA replies come at once (hub/bench_server.ps1, 2026-12-03)
$serverArgs = @("-m", $Model, "--host", "127.0.0.1", "--port", "8081", "-ngl", "99", "-c", "8192", "-np", "2", "-ctk", "q8_0", "-ctv", "q8_0", "--no-webui",
          "--jinja", "--reasoning-budget", "0")
# Speculative decoding with the 12B's own MTP head (0.47 GB): replies ~20-40% faster (hub/bench_server.ps1, 2026-12-05)
$mtp = "$env:USERPROFILE\paa-llm\models\mtp-gemma-4-12B-it-Q8_0.gguf"
if (Test-Path $mtp) { $serverArgs += @("--spec-type", "draft-mtp", "-md", $mtp, "-ngld", "99") }
# JSON via the environment: Start-Process re-splits arguments with spaces/quotes (the server then exits at once)
$env:LLAMA_ARG_CHAT_TEMPLATE_KWARGS = '{"enable_thinking":false}'
$mode = "rules"
if ($Lora) { $serverArgs += @("--lora", $Lora); $mode = "student" }   # fine-tuned: PAA's own prompt, no rules needed
$testLoras = @($TestLora -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ })   # several: ids 1, 2, ...
if ($Lora -and $testLoras) {
    foreach ($t in $testLoras) { $serverArgs += @("--lora", $t) }
    $serverArgs += "--lora-init-without-apply"
}
New-Item -ItemType Directory -Force "$env:USERPROFILE\.paa-hub" | Out-Null
Set-Content -Encoding ascii "$env:USERPROFILE\.paa-hub\llm_mode" $mode   # the hub reads this on every request
$log = "$env:USERPROFILE\paa-llm\server.log"
function Stop-Model { Get-Process llama-server -ErrorAction SilentlyContinue | Stop-Process -Force }   # one model server at a time (12 GB GPU)
function Test-ModelHealthy { try { (Invoke-WebRequest -UseBasicParsing -TimeoutSec 10 http://127.0.0.1:8081/health).Content -match "ok" } catch { $false } }
function Start-Model {
    Stop-Model
    Start-Sleep -Seconds 2
    $p = Start-Process -FilePath "$LlamaDir\llama-server.exe" -ArgumentList $serverArgs -WindowStyle Hidden -RedirectStandardError $log -PassThru
    Write-Host "$(Get-Date -Format HH:mm) model server starting ($(if ($Lora) { 'Gemma 4 12B + ' + (Split-Path -Leaf (Split-Path $Lora)) } else { 'Gemma 4 12B, untrained' })) ..."
    do {
        Start-Sleep -Seconds 2
        if ($p.HasExited) { Write-Host "model server stopped (exit $($p.ExitCode)); last lines of $log :"; Get-Content $log -Tail 15; return $null }
    } until (Test-ModelHealthy)
    if ($Lora -and $testLoras) {   # --lora-init-without-apply loaded all at 0: live adapter on, candidates off
        $scales = @('{"id":0,"scale":1}') + @(1..$testLoras.Count | ForEach-Object { '{"id":' + $_ + ',"scale":0}' })
        Invoke-RestMethod -Method Post -ContentType "application/json" -Uri http://127.0.0.1:8081/lora-adapters `
            -Body ('[' + ($scales -join ',') + ']') | Out-Null
        $i = 0
        foreach ($t in $testLoras) { $i++; Write-Host "test adapter $i loaded at scale 0: $(Split-Path -Leaf (Split-Path $t))" }
    }
    Write-Host "$(Get-Date -Format HH:mm) model ready"
    return $p
}
# --wa: also read WhatsApp Desktop's chat list (read-only; keep WhatsApp open or minimised, not closed)
# --shop: take shopping jobs for the PAA Shopper extension in Chrome (127.0.0.1:8766 only)
$hubArgs = @("`"$PSScriptRoot\server.py`"", "--llm", "http://127.0.0.1:8081", "--llm-prompt", $mode, "--wa", "--shop")
function Stop-Hub {
    # one hub at a time: an old one keeps its WhatsApp reader running and may hold the port
    Get-CimInstance Win32_Process -Filter "name='python.exe'" | Where-Object { $_.CommandLine -match 'server.py.*--(llm|wa|shop)' } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}
if ($Once) {
    if (-not (Start-Model)) { exit 1 }
    Write-Host "starting hub (prompt mode: $mode)"
    Stop-Hub
    python "$PSScriptRoot\server.py" --llm http://127.0.0.1:8081 --llm-prompt $mode --wa --shop
    exit $LASTEXITCODE
}
# supervise: the hub stays up while the model is paused (the phone falls back to its own rules meanwhile)
$model = $null; $hub = $null; $modelFails = 0; $hubFails = 0; $hubStarted = Get-Date; $sick = 0
while ($true) {
    if (Test-GameRunning) {
        if ($model -or (Get-Process llama-server -ErrorAction SilentlyContinue)) {
            Write-Host "$(Get-Date -Format HH:mm) game running: model server paused until it closes"
            Stop-Model; $model = $null
        }
    } elseif (-not $model -or $model.HasExited) {
        $model = Start-Model
        if ($model) { $modelFails = 0; $sick = 0 } else {
            $modelFails++
            if ($modelFails -ge 5) { Write-Host "model server failed 5 times in a row; giving up"; Stop-Hub; exit 1 }
            Start-Sleep -Seconds (30 * $modelFails); continue
        }
    } elseif (-not (Test-ModelHealthy)) {
        $sick++   # alive but not answering: restart after ~1 minute of that
        if ($sick -ge 3) { Write-Host "$(Get-Date -Format HH:mm) model server not answering; restarting"; Stop-Model; $model = $null; $sick = 0; continue }
    } else { $sick = 0 }
    if (-not $hub -or $hub.HasExited) {
        if ($hub) {
            Write-Host "$(Get-Date -Format HH:mm) hub stopped (exit $($hub.ExitCode))"
            if (((Get-Date) - $hubStarted).TotalSeconds -lt 120) { $hubFails++ } else { $hubFails = 0 }
            if ($hubFails -ge 5) { Write-Host "hub exited 5 times right after starting; giving up"; Stop-Model; exit 1 }
        }
        Stop-Hub
        Write-Host "$(Get-Date -Format HH:mm) starting hub (prompt mode: $mode)"
        $hub = Start-Process -FilePath "python" -ArgumentList $hubArgs -NoNewWindow -PassThru
        $hubStarted = Get-Date
    }
    Start-Sleep -Seconds 20
}
