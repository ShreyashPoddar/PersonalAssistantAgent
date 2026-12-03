# Try llama-server settings for PA reply speed (docs/build/SPEED_PLAN.md): start the model with extra args, wait until
# it answers, run hub\bench_reply.py, stop. Usage: powershell -File hub\bench_server.ps1 -Extra "-np 2"
# The live server is replaced while this runs (PAA's laptop AI is down ~1 min); restart it with start_laptop.ps1 after.
param([string]$Extra = "", [string]$Lora = "$env:USERPROFILE\paa-llm\lora\train-12b-v22\paa-lora.gguf")
$exe = "$env:USERPROFILE\paa-llm\llama.cpp\llama-server.exe"
$model = "$env:USERPROFILE\paa-llm\models\gemma-4-12b-it-qat-q4_0.gguf"
Get-Process llama-server -ErrorAction SilentlyContinue | Stop-Process -Force
Start-Sleep 2
$env:LLAMA_ARG_CHAT_TEMPLATE_KWARGS = '{"enable_thinking":false}'
$args = "-m `"$model`" --host 127.0.0.1 --port 8081 -ngl 99 --no-webui --jinja --reasoning-budget 0 --lora `"$Lora`" $Extra"
$log = "$env:USERPROFILE\paa-llm\server-bench.log"
$p = Start-Process -FilePath $exe -ArgumentList $args -WindowStyle Hidden -RedirectStandardError $log -PassThru
for ($i = 0; $i -lt 120; $i++) {
    Start-Sleep 1
    if ($p.HasExited) { Write-Host "server exited:"; Get-Content $log -Tail 8; exit 1 }
    try { if ((Invoke-WebRequest -UseBasicParsing http://127.0.0.1:8081/health -TimeoutSec 2).StatusCode -eq 200) { break } } catch {}
}
$out = "$env:USERPROFILE\paa-llm\bench-" + ($Extra -replace "[^\w]+", "_") + ".txt"
"== $Extra" | Out-File -Encoding utf8 $out
python "$PSScriptRoot\bench_reply.py" --rounds 2 *>> $out
