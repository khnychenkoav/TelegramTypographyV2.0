param(
    [Parameter(Mandatory = $true)][string]$Staging,
    [Parameter(Mandatory = $true)][string]$Zip
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'verified-download.ps1')
$root = Join-Path $Staging 'privacy-models-v1'
New-Item -ItemType Directory -Force -Path $root | Out-Null
$manifest = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot '../src/main/resources/privacy-model-pack.json') | ConvertFrom-Json
foreach ($asset in $manifest) {
    $target = Join-Path $root $asset.file
    Receive-VerifiedFile $asset.url $target $asset.sha256 $asset.bytes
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
