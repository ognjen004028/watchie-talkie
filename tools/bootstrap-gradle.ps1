$ErrorActionPreference = 'Stop'
$version = '8.11.1'
$expectedSha256 = 'f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6'
$cacheRoot = Join-Path $HOME '.gradle\watch-talkie'
$gradleHome = Join-Path $cacheRoot "gradle-$version"

if (Test-Path (Join-Path $gradleHome 'bin\gradle.bat')) {
    exit 0
}

New-Item -ItemType Directory -Path $cacheRoot -Force | Out-Null
$tempRoot = Join-Path $env:TEMP "watch-talkie-gradle-$version"
$archive = Join-Path $env:TEMP "gradle-$version-bin.zip"
try {
    $ProgressPreference = 'SilentlyContinue'
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -Uri "https://services.gradle.org/distributions/gradle-$version-bin.zip" -OutFile $archive
    $actualSha256 = (Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actualSha256 -ne $expectedSha256) {
        throw "Gradle archive checksum mismatch. Expected $expectedSha256, got $actualSha256."
    }

    if (Test-Path $tempRoot) { Remove-Item -LiteralPath $tempRoot -Recurse -Force }
    New-Item -ItemType Directory -Path $tempRoot -Force | Out-Null
    Expand-Archive -LiteralPath $archive -DestinationPath $tempRoot -Force
    if (Test-Path $gradleHome) { Remove-Item -LiteralPath $gradleHome -Recurse -Force }
    Move-Item -LiteralPath (Join-Path $tempRoot "gradle-$version") -Destination $gradleHome -Force
}
finally {
    if (Test-Path $archive) { Remove-Item -LiteralPath $archive -Force }
    if (Test-Path $tempRoot) { Remove-Item -LiteralPath $tempRoot -Recurse -Force }
}
