# Sends PAA's reply in the chat that's open in WhatsApp Desktop (owner-approved: PA replies only, open chat only,
# empty typing box only — the caller checks those). Reads {"text": ...} from stdin. Pastes via the clipboard (keeps
# emoji/Hindi intact), presses Enter, then restores the owner's clipboard and the window they were in.
$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Windows.Forms
Add-Type @"
using System; using System.Runtime.InteropServices;
public static class FG {
  [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
  [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr h);
  [DllImport("user32.dll")] public static extern void keybd_event(byte vk, byte scan, uint flags, UIntPtr extra);
}
"@
$req = [Console]::In.ReadToEnd() | ConvertFrom-Json
$p = Get-Process | Where-Object { $_.ProcessName -like '*WhatsApp*' -and $_.MainWindowHandle -ne 0 } | Select-Object -First 1
if (-not $p -or [FG]::IsIconic($p.MainWindowHandle)) { "no window"; exit }
$prev = [FG]::GetForegroundWindow()
$oldClip = $null; try { $oldClip = [System.Windows.Forms.Clipboard]::GetText() } catch {}
try {
  [System.Windows.Forms.Clipboard]::SetText([string]$req.text)
  [FG]::keybd_event(0x12, 0, 0, [UIntPtr]::Zero); [FG]::keybd_event(0x12, 0, 2, [UIntPtr]::Zero)   # Alt tap: lets us take the foreground
  [void][FG]::SetForegroundWindow($p.MainWindowHandle)
  Start-Sleep -Milliseconds 300
  if ([FG]::GetForegroundWindow() -ne $p.MainWindowHandle) { "not focused"; exit }
  [System.Windows.Forms.SendKeys]::SendWait("^v")
  Start-Sleep -Milliseconds 250
  [System.Windows.Forms.SendKeys]::SendWait("{ENTER}")
  Start-Sleep -Milliseconds 200
  "sent"
} finally {
  try { if ($oldClip) { [System.Windows.Forms.Clipboard]::SetText($oldClip) } else { [System.Windows.Forms.Clipboard]::Clear() } } catch {}
  if ($prev -ne [IntPtr]::Zero -and $prev -ne $p.MainWindowHandle) { [FG]::keybd_event(0x12, 0, 0, [UIntPtr]::Zero); [FG]::keybd_event(0x12, 0, 2, [UIntPtr]::Zero); [void][FG]::SetForegroundWindow($prev) }
}
