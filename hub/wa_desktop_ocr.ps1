# Reads the WhatsApp Desktop window with Windows' built-in offline OCR (no network, nothing saved).
# Prints one JSON object: {ok, w, h, lines:[{t, x, y, w, h}]} — coordinates in window pixels.
# Used by hub/wa_desktop.py; the capture uses PrintWindow (works even if other windows cover WhatsApp, not minimized).
param([string]$Out = "")
$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Drawing
Add-Type @"
using System; using System.Runtime.InteropServices;
public static class PW {
  [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr h, IntPtr hdc, uint f);
  [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
  [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr h);
  [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int L, T, R, B; }
}
"@
[void][PW]::SetProcessDPIAware()   # real pixels: at 150% scaling the window is 2582 wide, not 1721 (half the chat was cut off)
$p = Get-Process | Where-Object { $_.ProcessName -like '*WhatsApp*' -and $_.MainWindowHandle -ne 0 } | Select-Object -First 1
if (-not $p) { '{"ok":false,"why":"not running"}'; exit }
$h = $p.MainWindowHandle
if ([PW]::IsIconic($h)) { '{"ok":false,"why":"minimized"}'; exit }
$r = New-Object PW+RECT; [void][PW]::GetWindowRect($h, [ref]$r)
$w = $r.R - $r.L; $hh = $r.B - $r.T
$bmp = New-Object System.Drawing.Bitmap $w, $hh
$g = [System.Drawing.Graphics]::FromImage($bmp)
$hdc = $g.GetHdc(); [void][PW]::PrintWindow($h, $hdc, 2); $g.ReleaseHdc($hdc); $g.Dispose()   # 2 = PW_RENDERFULLCONTENT
$tmp = if ($Out) { $Out } else { Join-Path $env:TEMP "paa_wa_ocr.png" }
$bmp.Save($tmp, [System.Drawing.Imaging.ImageFormat]::Png); $bmp.Dispose()

Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Storage.StorageFile, Windows.Storage, ContentType = WindowsRuntime]
$null = [Windows.Media.Ocr.OcrEngine, Windows.Foundation, ContentType = WindowsRuntime]
$null = [Windows.Graphics.Imaging.BitmapDecoder, Windows.Foundation, ContentType = WindowsRuntime]
$asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
function Await($op, $type) { $t = $asTask.MakeGenericMethod($type).Invoke($null, @($op)); $t.Wait(-1) | Out-Null; $t.Result }
$file = Await ([Windows.Storage.StorageFile]::GetFileFromPathAsync($tmp)) ([Windows.Storage.StorageFile])
$stream = Await ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])
$dec = Await ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])
$sb = Await ($dec.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])
$eng = [Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages()
$res = Await ($eng.RecognizeAsync($sb)) ([Windows.Media.Ocr.OcrResult])
$stream.Dispose()
if (-not $Out) { Remove-Item $tmp -ErrorAction SilentlyContinue }
$lines = foreach ($l in $res.Lines) {
  $xs = $l.Words | ForEach-Object { $_.BoundingRect }
  $x = ($xs | Measure-Object -Property X -Minimum).Minimum; $y = ($xs | Measure-Object -Property Y -Minimum).Minimum
  $x2 = ($xs | ForEach-Object { $_.X + $_.Width } | Measure-Object -Maximum).Maximum
  $y2 = ($xs | ForEach-Object { $_.Y + $_.Height } | Measure-Object -Maximum).Maximum
  [pscustomobject]@{ t = $l.Text; x = [int]$x; y = [int]$y; w = [int]($x2 - $x); h = [int]($y2 - $y) }
}
[pscustomobject]@{ ok = $true; w = $w; h = $hh; lang = $eng.RecognizerLanguage.LanguageTag; lines = @($lines) } | ConvertTo-Json -Depth 4 -Compress
