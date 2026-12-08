param(
    [ValidatePattern('^\d+\.\d+\.\d+$')]
    [string]$Version = '3.3.13',
    [switch]$WithLocalAi,
    [switch]$IncludeCuda
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$stage = Join-Path $root "build/package-$Version"
$imageDir = Join-Path $stage 'image'
$installers = Join-Path $stage 'installer'
$output = Join-Path $root 'build/release'
$bundle = Join-Path $imageDir 'TypographyBot'

if (-not $IsWindows -and $env:OS -ne 'Windows_NT') { throw 'Windows packaging requires Windows.' }
if (-not $env:JAVA_HOME) { throw 'Set JAVA_HOME to a Windows x64 JDK 21.' }
$jpackage = Join-Path $env:JAVA_HOME 'bin/jpackage.exe'
if (-not (Test-Path -LiteralPath $jpackage)) { throw 'jpackage.exe is missing from JAVA_HOME.' }
if (Test-Path -LiteralPath $bundle) {
    $appImage = (Resolve-Path -LiteralPath $bundle).Path
    if (-not $appImage.StartsWith("$root\build\", [StringComparison]::OrdinalIgnoreCase)) {
        throw 'Package staging path is outside the build folder.'
    }
    Remove-Item -LiteralPath $appImage -Recurse -Force
}

foreach ($folder in @($imageDir, $installers, $output)) {
    New-Item -ItemType Directory -Force -Path $folder | Out-Null
}

if (-not (Get-Command candle.exe -ErrorAction SilentlyContinue) -or
    -not (Get-Command light.exe -ErrorAction SilentlyContinue)) {
    $wixDir = Join-Path $stage 'wix'
    $wixZip = Join-Path $stage 'wix.zip'
    $wixHash = '6AC824E1642D6F7277D0ED7EA09411A508F6116BA6FAE0AA5F2C7DAA2FF43D31'
    if (-not (Test-Path -LiteralPath $wixZip) -or (Get-FileHash $wixZip).Hash -ne $wixHash) {
        Invoke-WebRequest 'https://github.com/wixtoolset/wix3/releases/download/wix3141rtm/wix314-binaries.zip' -OutFile $wixZip
    }
    if ((Get-FileHash $wixZip).Hash -ne $wixHash) { throw 'WiX archive checksum does not match.' }
    Expand-Archive -LiteralPath $wixZip -DestinationPath $wixDir -Force
    $env:PATH = "$wixDir;$env:PATH"
}

Push-Location $root
try {
    Write-Host "[1/5] Running Kotlin tests and building application JARs"
    & .\gradlew.bat test installDist "-PreleaseVersion=$Version" --console=plain
    if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed.' }

    Write-Host "[2/5] Building the portable Windows application"
    & $jpackage --type app-image --dest $imageDir --name TypographyBot --app-version $Version `
        --input 'build/install/TypographyBot/lib' --main-jar "TypographyBot-$Version.jar" `
        --main-class com.azarin.typography.MainKt --vendor 'TypographyBot' --icon 'src/main/resources/img/slon.ico' --java-options '-Dfile.encoding=UTF-8' `
        --add-modules 'java.base,java.desktop,java.logging,java.net.http,java.naming,java.sql,java.management,java.xml,jdk.crypto.ec,jdk.unsupported'
    if ($LASTEXITCODE -ne 0) { throw 'Failed to build the portable Windows app.' }

    # Gson in the Telegram SDK uses jdk.unsupported to decode updates with no no-argument constructor.
    $runtimeModules = Get-Content -LiteralPath (Join-Path $bundle 'runtime/release') | Where-Object { $_ -like 'MODULES=*' }
    if ($runtimeModules -notmatch '(?:[" ])jdk\.unsupported(?:[" ]|$)') {
        throw 'The packaged runtime is missing jdk.unsupported (required by the Telegram SDK).'
    }

    $releaseExtras = @()
    if ($IncludeCuda -and -not $WithLocalAi) { throw 'IncludeCuda requires WithLocalAi.' }
    if ($WithLocalAi) {
        Write-Host "[3/5] Testing the bundled CPU models and local privacy decisions"
        $localAi = Join-Path $bundle 'app/local-ai'
        $cudaZip = Join-Path $output "TypographyBot-$Version-cuda-addon.zip"
        & (Join-Path $PSScriptRoot 'package-local-ai.ps1') -Destination $localAi -Cache (Join-Path $stage 'ai-cache') `
            -IncludeCuda:$IncludeCuda -CudaAddonZip $cudaZip

        # Public GitHub assets must stay under 2 GiB. Additional weights are not added to this bundle.
        $binarySize = (Get-ChildItem -LiteralPath $bundle -Recurse -File | Measure-Object -Property Length -Sum).Sum
        if ($binarySize -ge 2GB) { throw 'Bundle too large for this installer. Build CPU only or ship CUDA separately.' }
        $smoke = Start-Process -FilePath (Join-Path $bundle 'TypographyBot.exe') -ArgumentList '--local-ai-smoke' -Wait -PassThru
        if ($smoke.ExitCode -ne 0) { throw 'Bundled CPU model failed to answer the Windows smoke test.' }
        Write-Host 'Windows CPU 1.7B smoke passed (print quote).'
        $compactSmoke = Start-Process -FilePath (Join-Path $bundle 'TypographyBot.exe') -ArgumentList '--local-ai-smoke-compact' -Wait -PassThru
        if ($compactSmoke.ExitCode -ne 0) { throw 'Bundled CPU 0.6B privacy verifier failed clean/sensitive Windows smoke tests.' }
        Write-Host 'Windows CPU 0.6B smoke passed.'
        $privacyStaging = Join-Path $stage 'privacy-cache'
        $privacyZip = Join-Path $output "TypographyBot-$Version-privacy-models.zip"
        & (Join-Path $PSScriptRoot 'package-privacy-models.ps1') -Staging $privacyStaging -Zip $privacyZip
        $privacySmoke = Start-Process -FilePath (Join-Path $bundle 'TypographyBot.exe') `
            -ArgumentList @('--privacy-pack-smoke', ('"' + $privacyStaging + '"')) -Wait -PassThru
        if ($privacySmoke.ExitCode -ne 0) { throw 'Horizon/T-Decision privacy pack failed the Windows smoke test.' }
        Write-Host 'Windows Horizon and T-Decision smoke passed.'
        $releaseExtras += $privacyZip
        $releaseExtras += $cudaZip
    }

    $generatedInstaller = Join-Path $installers "TypographyBot-$Version.exe"
    if (Test-Path -LiteralPath $generatedInstaller) { Remove-Item -LiteralPath $generatedInstaller -Force }
    Write-Host "[4/5] Building the Windows installer (this can take several minutes)"
    & $jpackage --type exe --dest $installers --name TypographyBot --app-version $Version `
        --app-image $bundle --vendor 'TypographyBot' --win-per-user-install --win-menu --win-shortcut `
        --win-upgrade-uuid '7d496d92-511f-470b-a530-909b1b2ce31c'
    if ($LASTEXITCODE -ne 0) { throw 'Failed to build the Windows installer.' }
    # jpackage can exit successfully even if the native launcher failed to embed the MSI.
    $minimumInstallerSize = if ($WithLocalAi) { 1GB } else { 1MB }
    if ((Get-Item -LiteralPath $generatedInstaller).Length -lt $minimumInstallerSize) {
        throw 'The Windows installer is missing its embedded MSI payload.'
    }

    $portable = Join-Path $output "TypographyBot-$Version-windows-x64.zip"
    $installer = Join-Path $output "TypographyBot-$Version-windows-x64-setup.exe"
    Copy-Item -LiteralPath $generatedInstaller -Destination $installer -Force
    Write-Host "[5/5] Archiving and checksumming the installer and portable ZIP"
    & tar.exe -a -cf $portable -C $imageDir TypographyBot
    if ($LASTEXITCODE -ne 0) { throw 'Failed to archive the portable app.' }

    foreach ($asset in (@($installer, $portable) + $releaseExtras)) {
        if ((Get-Item -LiteralPath $asset).Length -ge 2GB) {
            throw 'Release asset is 2 GiB or larger and cannot be uploaded to GitHub.'
        }
    }

    $checksums = foreach ($asset in (@($installer, $portable) + $releaseExtras)) {
        "$((Get-FileHash -LiteralPath $asset -Algorithm SHA256).Hash.ToLowerInvariant())  $(Split-Path -Leaf $asset)"
    }
    $checksums | Set-Content -LiteralPath (Join-Path $output "SHA256SUMS-$Version.txt") -Encoding ASCII
    Get-Item -LiteralPath (@($installer, $portable, (Join-Path $output "SHA256SUMS-$Version.txt")) + $releaseExtras)
} finally {
    Pop-Location
}
