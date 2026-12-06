# Genera los iconos de la app (web, Android, iOS) y la insignia monocroma de las notificaciones
# a partir del logo oficial que ya esta en Splash.imageset.
#
# Uso (desde la raiz del proyecto):
#   powershell -ExecutionPolicy Bypass -File .\scripts\generar-iconos.ps1
#
# Es seguro ejecutarlo varias veces: solo sobrescribe los iconos generados.
# (Archivo en ASCII a proposito: Windows PowerShell 5.1 lee mal los acentos sin BOM.)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$raiz = Split-Path -Parent $PSScriptRoot
$origen = Join-Path $raiz 'frontend\ios\App\App\Assets.xcassets\Splash.imageset\Default@1x~universal~anyany.png'
if (-not (Test-Path $origen)) { throw "No se encontro el logo: $origen" }

function Nuevo-Lienzo([int]$lado, [bool]$sinAlfa = $false) {
    $formato = [System.Drawing.Imaging.PixelFormat]::Format32bppArgb
    if ($sinAlfa) { $formato = [System.Drawing.Imaging.PixelFormat]::Format24bppRgb }
    $bmp = New-Object System.Drawing.Bitmap($lado, $lado, $formato)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $g.CompositingQuality = [System.Drawing.Drawing2D.CompositingQuality]::HighQuality
    return @{ Bmp = $bmp; G = $g }
}

function Guardar($bmp, [string]$ruta) {
    $dir = Split-Path -Parent $ruta
    if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir | Out-Null }
    $bmp.Save($ruta, [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()
    Write-Host ("  OK  " + $ruta.Substring($raiz.Length + 1))
}

function Redimensionar($fuente, [int]$lado, [bool]$sinAlfa = $false) {
    $l = Nuevo-Lienzo $lado $sinAlfa
    $l.G.DrawImage($fuente, 0, 0, $lado, $lado)
    $l.G.Dispose()
    return $l.Bmp
}

function Redondo($cuadrado, [int]$lado) {
    $l = Nuevo-Lienzo $lado
    $ruta = New-Object System.Drawing.Drawing2D.GraphicsPath
    $ruta.AddEllipse(0, 0, $lado, $lado)
    $l.G.SetClip($ruta)
    $l.G.DrawImage($cuadrado, 0, 0, $lado, $lado)
    $l.G.Dispose()
    $ruta.Dispose()
    return $l.Bmp
}

# Primer plano del icono adaptativo de Android: lienzo de 108dp con el logo al 71%
# (la zona visible es el 66% central, asi el recorte circular no corta el logo).
function Primer-Plano($fuente, [int]$lienzo) {
    $l = Nuevo-Lienzo $lienzo
    $interior = [int]($lienzo * 0.71)
    $x = [int](($lienzo - $interior) / 2)
    $l.G.DrawImage($fuente, $x, $x, $interior, $interior)
    $l.G.Dispose()
    return $l.Bmp
}

function Punto([double]$x, [double]$y, [double]$escala) {
    return New-Object System.Drawing.PointF([single]($x * $escala), [single]($y * $escala))
}

# Insignia (badge) de notificaciones: silueta BLANCA sobre fondo transparente.
# Android solo usa el canal alfa; un logo a color se veria como un circulo blanco.
function Insignia([int]$lado) {
    $e = $lado / 24.0
    $l = Nuevo-Lienzo $lado
    $ruta = New-Object System.Drawing.Drawing2D.GraphicsPath([System.Drawing.Drawing2D.FillMode]::Alternate)
    $ruta.StartFigure()
    $ruta.AddLine((Punto 12 1 $e), (Punto 3 5 $e))
    $ruta.AddLine((Punto 3 5 $e), (Punto 3 11 $e))
    $ruta.AddBezier((Punto 3 11 $e), (Punto 3 16.55 $e), (Punto 6.84 21.74 $e), (Punto 12 23 $e))
    $ruta.AddBezier((Punto 12 23 $e), (Punto 17.16 21.74 $e), (Punto 21 16.55 $e), (Punto 21 11 $e))
    $ruta.AddLine((Punto 21 11 $e), (Punto 21 5 $e))
    $ruta.CloseFigure()
    # Rayo recortado (modo Alternate = hueco dentro del escudo)
    $ruta.StartFigure()
    $rayo = [System.Drawing.PointF[]]@(
        (Punto 13.2 6.5 $e), (Punto 8.5 13 $e), (Punto 11.5 13 $e),
        (Punto 10.7 17.5 $e), (Punto 15.5 11 $e), (Punto 12.5 11 $e))
    $ruta.AddPolygon($rayo)
    $l.G.FillPath([System.Drawing.Brushes]::White, $ruta)
    $l.G.Dispose()
    $ruta.Dispose()
    return $l.Bmp
}

Write-Host "Leyendo el logo: $origen"
$logo = [System.Drawing.Image]::FromFile($origen)
try {
    # Se reduce primero a 1024 para que los tamanos pequenos salgan nitidos
    $base = Redimensionar $logo 1024

    Write-Host "Web / notificaciones:"
    Guardar (Redimensionar $base 512) (Join-Path $raiz 'frontend\public\icon-512.png')
    Guardar (Redimensionar $base 192) (Join-Path $raiz 'frontend\public\icon-192.png')
    Guardar (Insignia 96) (Join-Path $raiz 'frontend\public\badge-96.png')

    Write-Host "iOS:"
    Guardar (Redimensionar $base 1024 $true) (Join-Path $raiz 'frontend\ios\App\App\Assets.xcassets\AppIcon.appiconset\AppIcon-512@2x.png')

    Write-Host "Android:"
    $densidades = [ordered]@{ mdpi = 1.0; hdpi = 1.5; xhdpi = 2.0; xxhdpi = 3.0; xxxhdpi = 4.0 }
    foreach ($d in $densidades.Keys) {
        $f = $densidades[$d]
        $carpeta = Join-Path $raiz ("frontend\android\app\src\main\res\mipmap-" + $d)
        $lado = [int](48 * $f)
        $cuadrado = Redimensionar $base $lado
        Guardar (Redondo $cuadrado $lado) (Join-Path $carpeta 'ic_launcher_round.png')
        Guardar $cuadrado (Join-Path $carpeta 'ic_launcher.png')
        Guardar (Primer-Plano $base ([int](108 * $f))) (Join-Path $carpeta 'ic_launcher_foreground.png')
    }
    $base.Dispose()
}
finally {
    $logo.Dispose()
}

Write-Host ""
Write-Host "Listo. Siguiente paso: en frontend ejecuta  npx cap sync  y recompila la app."
