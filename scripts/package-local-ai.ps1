param(
    [Parameter(Mandatory = $true)][string]$Destination,
    [Parameter(Mandatory = $true)][string]$Cache,
    [switch]$IncludeCuda,
    [string]$CudaAddonZip
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'verified-download.ps1')
New-Item -ItemType Directory -Force -Path $Cache, $Destination | Out-Null
$release = 'https://github.com/ggml-org/llama.cpp/releases/download/b13043'
$compactWeights = 'https://huggingface.co/ggml-org/Qwen3-0.6B-GGUF/resolve/afe8ad3577aa22500b3cd1c880f153b3b0e1cae8'
$weights = 'https://huggingface.co/ggml-org/Qwen3-1.7B-GGUF/resolve/daeb8e2d528a760970442092f6bf1e55c3b659eb'

function Get-VerifiedAsset([string]$Url, [string]$Name, [string]$Hash) {
    $target = Join-Path $Cache $Name
    Receive-VerifiedFile $Url $target $Hash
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

if ($IncludeCuda -or $CudaAddonZip) {
    $cudaName = 'llama-b13043-bin-win-cuda-12.4-x64.zip'
    $cudaRuntimeName = 'cudart-llama-bin-win-cuda-12.4-x64.zip'
    $cuda = Get-VerifiedAsset "$release/$cudaName" $cudaName 'a43b0335fbd77dcd1849db01d797c85069dd355114be7fc679371eab8f955cd3'
    $runtime = Get-VerifiedAsset "$release/$cudaRuntimeName" $cudaRuntimeName '8c79a9b226de4b3cacfd1f83d24f962d0773be79f1e7b75c6af4ded7e32ae1d6'

    $stage = Join-Path $Cache 'cuda-stage'
    if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $stage | Out-Null
    Expand-Archive -LiteralPath $cuda -DestinationPath $stage -Force
    Expand-Archive -LiteralPath $runtime -DestinationPath $stage -Force
    $server = Get-ChildItem -LiteralPath $stage -Recurse -Filter 'llama-server.exe' -File | Select-Object -First 1
    if (-not $server) { throw 'Unexpected llama.cpp CUDA archive layout.' }
    if ($server.Directory.FullName -ne (Resolve-Path -LiteralPath $stage).Path) {
        # llama.cpp archives usually unpack flat. Flatten the few files if a release adds a folder.
        $flat = Join-Path $Cache 'cuda-flat'
        if (Test-Path -LiteralPath $flat) { Remove-Item -LiteralPath $flat -Recurse -Force }
        New-Item -ItemType Directory -Force -Path $flat | Out-Null
        Get-ChildItem -LiteralPath $stage -Recurse -File | ForEach-Object {
            Copy-Item -LiteralPath $_.FullName -Destination (Join-Path $flat $_.Name) -Force
        }
        $stage = $flat
    }
    if (-not (Test-Path -LiteralPath (Join-Path $stage 'llama-server.exe') -PathType Leaf)) {
        throw 'Unexpected llama.cpp CUDA archive layout.'
    }

    if ($IncludeCuda) {
        $cudaDir = Join-Path $Destination 'cuda'
        New-Item -ItemType Directory -Force -Path $cudaDir | Out-Null
        Get-ChildItem -LiteralPath $stage -File | Copy-Item -Destination $cudaDir -Force
    }

    if ($CudaAddonZip) {
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $CudaAddonZip) | Out-Null
        if (Test-Path -LiteralPath $CudaAddonZip) { Remove-Item -LiteralPath $CudaAddonZip -Force }
        $addonFiles = @(Get-ChildItem -LiteralPath $stage -File | ForEach-Object Name)
        & tar.exe -a -cf $CudaAddonZip -C $stage @addonFiles
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $CudaAddonZip)) {
            throw 'Failed to build the CUDA add-on ZIP.'
        }
        if ((Get-Item -LiteralPath $CudaAddonZip).Length -ge 2GB) {
            throw 'CUDA add-on ZIP is 2 GiB or larger and cannot be uploaded to GitHub.'
        }
    }
}
