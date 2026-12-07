param(
    [Parameter(Mandatory = $true)][string]$Staging,
    [Parameter(Mandatory = $true)][string]$Zip
)
$ErrorActionPreference = 'Stop'
$root = Join-Path $Staging 'privacy-models-v1'
New-Item -ItemType Directory -Force -Path $root | Out-Null
$manifest = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot '../src/main/resources/privacy-model-pack.json') | ConvertFrom-Json
foreach ($asset in $manifest) {
    $target = Join-Path $root $asset.file
    if ((Test-Path -LiteralPath $target -PathType Leaf) -and
        (Get-Item -LiteralPath $target).Length -eq $asset.bytes -and
        (Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -eq $asset.sha256) { continue }
    $temporary = "$target.download"
    try {
        & curl.exe -fsSL --retry 3 --max-time 600 --output $temporary $asset.url
        if ($LASTEXITCODE -ne 0) { throw "Download failed: $($asset.file)" }
        if ((Get-Item -LiteralPath $temporary).Length -ne $asset.bytes -or
            (Get-FileHash -LiteralPath $temporary -Algorithm SHA256).Hash -ne $asset.sha256) {
            throw "SHA-256 mismatch: $($asset.file)"
        }
        Move-Item -LiteralPath $temporary -Destination $target -Force
    } finally {
        if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -Force }
    }
}
@'
Horizon Labs: PII Redactor Small, Apache-2.0
https://huggingface.co/Horizon-Labs/pii-redactor-small

T-Tech: T-Decision-1 0.8B (Q4_K_M), Apache-2.0
https://huggingface.co/t-tech/T-Decision-1-0.8B-GGUF

Only model files are provided. Customer data is processed locally by TypographyBot.
'@ | Set-Content -LiteralPath (Join-Path $root 'NOTICES.txt') -Encoding UTF8
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'licenses/Qwen3-0.6B.txt') -Destination (Join-Path $root 'Apache-2.0.txt') -Force
$assetNames = @($manifest | ForEach-Object { $_.file }) + @('NOTICES.txt', 'Apache-2.0.txt')
if (Test-Path -LiteralPath $Zip) { Remove-Item -LiteralPath $Zip -Force }
& tar.exe -a -cf $Zip -C $root @assetNames
if ($LASTEXITCODE -ne 0 -or (Get-Item -LiteralPath $Zip).Length -ge 2GB) { throw 'Privacy pack ZIP failed or exceeds the GitHub asset limit.' }
