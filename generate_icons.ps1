Add-Type -AssemblyName System.Drawing

function Resize-Image {
    param(
        [string]$SourcePath,
        [string]$DestinationPath,
        [int]$Width,
        [int]$Height,
        [bool]$IsRound = $false
    )

    $srcImg = [System.Drawing.Image]::FromFile($SourcePath)
    $destBmp = New-Object System.Drawing.Bitmap($Width, $Height)
    $graphics = [System.Drawing.Graphics]::FromImage($destBmp)

    $graphics.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $graphics.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
    $graphics.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $graphics.CompositingQuality = [System.Drawing.Drawing2D.CompositingQuality]::HighQuality
    $graphics.Clear([System.Drawing.Color]::Transparent)

    if ($IsRound) {
        $path = New-Object System.Drawing.Drawing2D.GraphicsPath
        $path.AddEllipse(0, 0, $Width, $Height)
        $graphics.SetClip($path)
    }

    $graphics.DrawImage($srcImg, 0, 0, $Width, $Height)

    $destDir = Split-Path -Parent $DestinationPath
    if (-not (Test-Path $destDir)) {
        New-Item -ItemType Directory -Path $destDir -Force | Out-Null
    }

    $destBmp.Save($DestinationPath, [System.Drawing.Imaging.ImageFormat]::Png)

    $graphics.Dispose()
    $destBmp.Dispose()
    $srcImg.Dispose()
}

$iconSrc = "resources/icon.png"
$fgSrc = "resources/icon_foreground.png"
$splashSrc = "resources/splash.png"

$resDir = "app/src/main/res"

# Mipmaps
$densities = @(
    @{ Name = "mdpi"; LauncherSize = 48; FgSize = 108 },
    @{ Name = "hdpi"; LauncherSize = 72; FgSize = 162 },
    @{ Name = "xhdpi"; LauncherSize = 96; FgSize = 216 },
    @{ Name = "xxhdpi"; LauncherSize = 144; FgSize = 324 },
    @{ Name = "xxxhdpi"; LauncherSize = 192; FgSize = 432 }
)

foreach ($d in $densities) {
    $dir = "$resDir/mipmap-$($d.Name)"
    Resize-Image -SourcePath $iconSrc -DestinationPath "$dir/ic_launcher.png" -Width $d.LauncherSize -Height $d.LauncherSize
    Resize-Image -SourcePath $iconSrc -DestinationPath "$dir/ic_launcher_round.png" -Width $d.LauncherSize -Height $d.LauncherSize -IsRound $true
    Resize-Image -SourcePath $fgSrc -DestinationPath "$dir/ic_launcher_foreground.png" -Width $d.FgSize -Height $d.FgSize
    Write-Host "Generated mipmaps for $($d.Name)"
}

# Splash screens
Resize-Image -SourcePath $splashSrc -DestinationPath "$resDir/drawable/splash.png" -Width 480 -Height 320
Resize-Image -SourcePath $splashSrc -DestinationPath "$resDir/drawable-land-mdpi/splash.png" -Width 480 -Height 320
Resize-Image -SourcePath $splashSrc -DestinationPath "$resDir/drawable-land-hdpi/splash.png" -Width 800 -Height 480
Resize-Image -SourcePath $splashSrc -DestinationPath "$resDir/drawable-land-xhdpi/splash.png" -Width 1280 -Height 720
Resize-Image -SourcePath $splashSrc -DestinationPath "$resDir/drawable-land-xxhdpi/splash.png" -Width 1600 -Height 960
Resize-Image -SourcePath $splashSrc -DestinationPath "$resDir/drawable-land-xxxhdpi/splash.png" -Width 1920 -Height 1280

Resize-Image -SourcePath $splashSrc -DestinationPath "$resDir/drawable-port-mdpi/splash.png" -Width 320 -Height 480
Resize-Image -SourcePath $splashSrc -DestinationPath "$resDir/drawable-port-hdpi/splash.png" -Width 480 -Height 800
Resize-Image -SourcePath $splashSrc -DestinationPath "$resDir/drawable-port-xhdpi/splash.png" -Width 720 -Height 1280
Resize-Image -SourcePath $splashSrc -DestinationPath "$resDir/drawable-port-xxhdpi/splash.png" -Width 960 -Height 1600
Resize-Image -SourcePath $splashSrc -DestinationPath "$resDir/drawable-port-xxxhdpi/splash.png" -Width 1280 -Height 1920

Write-Host "All icons and splash screens successfully generated from resources/!"
