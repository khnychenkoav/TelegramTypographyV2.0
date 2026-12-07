function Receive-VerifiedFile([string]$Uri, [string]$Target, [string]$Sha256, [long]$Bytes = 0) {
    function Matches([string]$Path) {
        return (Test-Path -LiteralPath $Path -PathType Leaf) -and
            ($Bytes -eq 0 -or (Get-Item -LiteralPath $Path).Length -eq $Bytes) -and
            (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash -eq $Sha256
    }

    if (Matches $Target) { return }
    $partial = "$Target.download"
    for ($attempt = 1; $attempt -le 10; $attempt++) {
        if (Matches $partial) {
            Move-Item -LiteralPath $partial -Destination $Target -Force
            return
        }
        # A fresh HTTPS redirect avoids resuming through an expired CDN redirect.
        $separator = if ($Uri.Contains('?')) { '&' } else { '?' }
        $address = if ($Uri.StartsWith('https://huggingface.co/')) {
            "$Uri${separator}download=true&transfer=$([guid]::NewGuid().ToString('N'))"
        } else { $Uri }
        $options = @('--fail', '--location', '--silent', '--show-error', '--connect-timeout', '20',
            '--speed-limit', '1024', '--speed-time', '45', '--continue-at', '-', '--output', $partial)
        & curl.exe @options $address
        $code = $LASTEXITCODE
        if (Matches $partial) {
            Move-Item -LiteralPath $partial -Destination $Target -Force
            return
        }
        if (($code -eq 33 -or $code -eq 0 -or ($Bytes -gt 0 -and
            (Test-Path -LiteralPath $partial) -and (Get-Item -LiteralPath $partial).Length -ge $Bytes)) -and
            (Test-Path -LiteralPath $partial -PathType Leaf)) {
            Remove-Item -LiteralPath $partial -Force
        }
        Start-Sleep -Seconds ([math]::Min($attempt, 5))
    }
    throw "Не удалось получить проверенный файл $(Split-Path -Leaf $Target). Незавершённая загрузка сохранена для повтора."
}
