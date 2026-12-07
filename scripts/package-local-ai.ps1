param(
    [Parameter(Mandatory = $true)][string]$Destination,
    [Parameter(Mandatory = $true)][string]$Cache,
    [switch]$IncludeCuda
)

$ErrorActionPreference = 'Stop'
New-Item -ItemType Directory -Force -Path $Cache, $Destination | Out-Null
$release = 'https://github.com/ggml-org/llama.cpp/releases/download/b13043'
$compactWeights = 'https://huggingface.co/ggml-org/Qwen3-0.6B-GGUF/resolve/afe8ad3577aa22500b3cd1c880f153b3b0e1cae8'
$weights = 'https://huggingface.co/ggml-org/Qwen3-1.7B-GGUF/resolve/daeb8e2d528a760970442092f6bf1e55c3b659eb'

function Get-VerifiedAsset([string]$Url, [string]$Name, [string]$Hash) {
    $target = Join-Path $Cache $Name
    if (-not (Test-Path -LiteralPath $target) -or (Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash -ne $Hash) {
        $temporary = "$target.download"
        & curl.exe --fail --location --retry 3 --silent --show-error --output $temporary $Url
        if ($LASTEXITCODE -ne 0) { throw "Download failed: $Name" }
        if ((Get-FileHash -LiteralPath $temporary -Algorithm SHA256).Hash -ne $Hash) {
            Remove-Item -LiteralPath $temporary -Force
            throw "SHA-256 mismatch: $Name"
        }
        Move-Item -LiteralPath $temporary -Destination $target -Force
    }
    return $target
}

$cpuName = 'llama-b13043-bin-win-cpu-x64.zip'
$cpu = Get-VerifiedAsset "$release/$cpuName" $cpuName 'cda6bd83045242f4d1490bc7ff7bf44720db61e71175d23a67c7a86cc5d57886'
$cpuDir = Join-Path $Destination 'cpu'
Expand-Archive -LiteralPath $cpu -DestinationPath $cpuDir -Force
if (-not (Test-Path -LiteralPath (Join-Path $cpuDir 'llama-server.exe') -PathType Leaf)) {
    throw 'Unexpected llama.cpp CPU archive layout.'
}

$modelName = 'Qwen3-1.7B-Q4_K_M.gguf'
$model = Get-VerifiedAsset "$weights/$modelName" $modelName 'd2387ca2dbfee2ffabce7120d3770dadca0b293052bc2f0e138fdc940d9bc7b5'
$models = Join-Path $Destination 'models'
New-Item -ItemType Directory -Force -Path $models | Out-Null
Copy-Item -LiteralPath $model -Destination (Join-Path $models $modelName) -Force

$compactName = 'Qwen3-0.6B-Q4_0.gguf'
$compact = Get-VerifiedAsset "$compactWeights/$compactName" $compactName 'da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4'
Copy-Item -LiteralPath $compact -Destination (Join-Path $models $compactName) -Force

$licenses = Join-Path $Destination 'licenses'
New-Item -ItemType Directory -Force -Path $licenses | Out-Null
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'licenses/llama.cpp.txt') -Destination $licenses -Force
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'licenses/Qwen3-1.7B.txt') -Destination $licenses -Force

Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'licenses/Qwen3-0.6B.txt') -Destination $licenses -Force

if ($IncludeCuda) {
    $cudaName = 'llama-b13043-bin-win-cuda-12.4-x64.zip'
    $cudaRuntimeName = 'cudart-llama-bin-win-cuda-12.4-x64.zip'
    $cuda = Get-VerifiedAsset "$release/$cudaName" $cudaName 'a43b0335fbd77dcd1849db01d797c85069dd355114be7fc679371eab8f955cd3'
    $runtime = Get-VerifiedAsset "$release/$cudaRuntimeName" $cudaRuntimeName '8c79a9b226de4b3cacfd1f83d24f962d0773be79f1e7b75c6af4ded7e32ae1d6'
    $cudaDir = Join-Path $Destination 'cuda'
    Expand-Archive -LiteralPath $cuda -DestinationPath $cudaDir -Force
    Expand-Archive -LiteralPath $runtime -DestinationPath $cudaDir -Force
    if (-not (Test-Path -LiteralPath (Join-Path $cudaDir 'llama-server.exe') -PathType Leaf)) {
        throw 'Unexpected llama.cpp CUDA archive layout.'
    }
}
