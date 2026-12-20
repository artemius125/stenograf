param(
    [string]$TaktAssets = "",
    [string]$TaktApk = ""
)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$assets = Join-Path $root "app\src\main\assets"
New-Item -ItemType Directory -Force $assets | Out-Null
$expected = @{
    "gigaam_int8.onnx" = "920af7c7d9ac30ba738407fbbceac3041f2c271aec6df3445672a1df3fe6d610"
    "gigaam_int8.weights.pack" = "3d348a21852906a4d96efa556b653ca283338648ba42a5f8de4ed297a49dd91b"
    "vocab.txt" = "17079ba9b6c4e9fdb99075c6a3b191b7d8030354b2eca3d05c0cbd018d4fe428"
    "licenses.txt" = "0796599984b163612798d64a437fc6881429327dafbcd1ef72719e0c55dcbd21"
    "gigaam_vad.onnx" = "d1f2e2626681d7556b4668ef28e8c5b849c845c0be8e792fdf51d2f78d397e0e"
}

if (-not $TaktAssets) {
    $candidates = @(
        (Join-Path $root "..\Голосовая клавиатура\app\src\main\assets"),
        (Join-Path $root "..\takt-keyboard\app\src\main\assets")
    )
    foreach ($c in $candidates) { if (Test-Path (Join-Path $c "gigaam_int8.weights.pack")) { $TaktAssets = $c; break } }
}

if ($TaktApk) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead((Resolve-Path $TaktApk))
    try {
        foreach ($name in @("gigaam_int8.onnx", "gigaam_int8.weights.pack", "vocab.txt", "licenses.txt")) {
            $entry = $zip.GetEntry("assets/$name")
            if (-not $entry) { throw "В APK нет assets/$name" }
            [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $assets $name), $true)
        }
    } finally { $zip.Dispose() }
} elseif ($TaktAssets -and (Test-Path $TaktAssets)) {
    foreach ($name in @("gigaam_int8.onnx", "gigaam_int8.weights.pack", "vocab.txt", "licenses.txt")) {
        Copy-Item (Join-Path $TaktAssets $name) (Join-Path $assets $name) -Force
    }
} else {
    $vad = Join-Path $assets "gigaam_vad.onnx"
    $needVad = -not (Test-Path $vad)
    if ($needVad) {
        Write-Host "Скачиваю GigaAM VAD..."
        Invoke-WebRequest -UseBasicParsing "https://huggingface.co/istupakov/gigaam-vad-onnx/resolve/main/vad.onnx" -OutFile $vad
        Invoke-WebRequest -UseBasicParsing "https://huggingface.co/istupakov/gigaam-vad-onnx/resolve/main/LICENSE" -OutFile (Join-Path $root "docs\LICENSE-GigaAM-VAD.txt")
    }
    throw "Не найден каталог ассетов Такта. Передайте -TaktAssets <путь> или -TaktApk <путь к takt-1.8.1-arm64.apk> (скачать: https://github.com/artemius125/takt-keyboard/releases)."
}

$vad = Join-Path $assets "gigaam_vad.onnx"
if (-not (Test-Path $vad)) {
    Write-Host "Скачиваю GigaAM VAD..."
    Invoke-WebRequest -UseBasicParsing "https://huggingface.co/istupakov/gigaam-vad-onnx/resolve/main/vad.onnx" -OutFile $vad
}

foreach ($name in $expected.Keys) {
    $p = Join-Path $assets $name
    if (-not (Test-Path $p)) { throw "Нет файла $name" }
    $hash = (Get-FileHash $p -Algorithm SHA256).Hash.ToLower()
    if ($hash -ne $expected[$name]) { throw "SHA-256 не совпал для $name : $hash" }
    Write-Host "OK $name $($hash.Substring(0,12))…"
}
Write-Host "Ассеты моделей готовы."
