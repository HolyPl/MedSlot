param(
    [string]$JarPath = (Join-Path $PSScriptRoot '../backend/medslot-server/target/medslot-server-0.0.1-SNAPSHOT.jar')
)

$ErrorActionPreference = 'Stop'
$jar = (Resolve-Path -LiteralPath $JarPath).Path
$java = (Get-Command java -ErrorAction Stop).Source
$outputDir = Join-Path (Split-Path $jar) ('smoke-' + [guid]::NewGuid().ToString('N'))
[IO.Directory]::CreateDirectory($outputDir) | Out-Null
$stdout = Join-Path $outputDir 'stdout.log'
$stderr = Join-Path $outputDir 'stderr.log'
$process = $null

try {
    # Port 0 lets the OS choose a free port; never stop another developer's server.
    $process = Start-Process -FilePath $java -ArgumentList @('-jar', "`"$jar`"", '--server.port=0', '--server.address=127.0.0.1') `
        -WindowStyle Hidden -PassThru -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    $deadline = [DateTime]::UtcNow.AddSeconds(30)
    $port = $null
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($process.HasExited) { throw "Server exited before startup. See $outputDir" }
        $log = Get-Content -LiteralPath $stdout -Raw -ErrorAction SilentlyContinue
        if ($log -match 'Tomcat started on port (\d+)') {
            $port = [int]$Matches[1]
            break
        }
        Start-Sleep -Milliseconds 250
    }
    if (-not $port) { throw "Startup exceeded 30 seconds. See $outputDir" }

    $baseUrl = "http://127.0.0.1:$port"
    foreach ($path in @('/actuator/health', '/actuator/health/liveness', '/actuator/health/readiness')) {
        $response = Invoke-WebRequest -Uri ($baseUrl + $path) -TimeoutSec 5
        $content = $response.Content
        if ($content -is [byte[]]) { $content = [Text.Encoding]::UTF8.GetString($content) }
        $body = $content | ConvertFrom-Json
        if ($response.StatusCode -ne 200 -or $body.status -ne 'UP') {
            throw "Unhealthy response at ${path}: HTTP $($response.StatusCode), body=$content"
        }
        if ($body.PSObject.Properties.Name -contains 'components' -or $body.PSObject.Properties.Name -contains 'details') {
            throw "Health details exposed at $path"
        }
    }
    $result = [ordered]@{
        status = 'PASS'
        java = $java
        port = $port
        jar = $jar
        health = 'UP'
        liveness = 'UP'
        readiness = 'UP'
        logs = $outputDir
    }
    $result | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $outputDir 'result.json') -Encoding utf8
    $result | ConvertTo-Json
} finally {
    if ($process -and -not $process.HasExited) {
        Stop-Process -Id $process.Id -Force
        $process.WaitForExit()
    }
}
