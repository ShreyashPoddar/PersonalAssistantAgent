# Optional: start PAA's laptop model + hub automatically when you sign in to Windows (after a reboot the hub
# otherwise stays down until someone runs start_laptop.ps1). Creates a per-user Task Scheduler entry
# "PAA laptop hub" that runs hub\start_laptop.ps1 minimised, 1 minute after logon (Tailscale needs a moment;
# the hub also waits up to 3 minutes for it). No admin rights, nothing leaves the laptop.
#   powershell -ExecutionPolicy Bypass -File hub\install_autostart.ps1            # install / update
#   powershell -ExecutionPolicy Bypass -File hub\install_autostart.ps1 -Remove    # remove
param([switch]$Remove)
$name = "PAA laptop hub"
if ($Remove) {
    Unregister-ScheduledTask -TaskName $name -Confirm:$false -ErrorAction SilentlyContinue
    Write-Host "removed '$name'"
    exit 0
}
$script = Join-Path $PSScriptRoot "start_laptop.ps1"
$action = New-ScheduledTaskAction -Execute "powershell.exe" `
    -Argument "-NoProfile -ExecutionPolicy Bypass -WindowStyle Minimized -File `"$script`""
$trigger = New-ScheduledTaskTrigger -AtLogOn -User "$env:USERDOMAIN\$env:USERNAME"
$trigger.Delay = "PT1M"
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries `
    -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew
Register-ScheduledTask -TaskName $name -Action $action -Trigger $trigger -Settings $settings `
    -Description "Starts PAA's local model server and hub (hub\start_laptop.ps1) after logon" -Force | Out-Null
Write-Host "installed '$name': runs $script 1 minute after you sign in"
