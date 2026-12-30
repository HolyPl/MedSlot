param(
    [string]$DbName = 'ms_int_20261229_int01',
    [string]$RunTag = '20261229_int01',
    [int]$Port = 18080,
    [string]$LogFile = 'backend/.verify-logs/d-int-02/server.log',
    [string]$PidFile = 'backend/.verify-logs/d-int-02/server.pid',
    [switch]$Foreground
)
$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$pgPw = [IO.File]::ReadAllText((Join-Path $repoRoot 'deploy\.secrets\pg_password')).Trim()
$mqPw = [IO.File]::ReadAllText((Join-Path $repoRoot 'deploy\.secrets\mq_password')).Trim()

$javaExe = 'C:\Program Files\Java\jdk-21\bin\java.exe'
if (-not (Test-Path $javaExe)) { throw "JDK 21 not found at $javaExe" }
$jarPath = Join-Path $repoRoot 'backend\medslot-server\target\medslot-server-0.0.1-SNAPSHOT.jar'
if (-not (Test-Path $jarPath)) { throw "Server JAR not found at $jarPath" }

$absLog = if ([IO.Path]::IsPathRooted($LogFile)) { $LogFile } else { Join-Path $repoRoot $LogFile }
$absPid = if ([IO.Path]::IsPathRooted($PidFile)) { $PidFile } else { Join-Path $repoRoot $PidFile }
New-Item -ItemType Directory -Force -Path (Split-Path $absLog -Parent) | Out-Null
$errLog = $absLog + '.err'

$env:MEDSLOT_DB_URL = "jdbc:postgresql://127.0.0.1:55432/$DbName"
$env:MEDSLOT_DB_USER = 'medslot'
$env:MEDSLOT_DB_PASSWORD = $pgPw
$env:MEDSLOT_REDIS_URI = 'redis://127.0.0.1:16379/0'
$env:MEDSLOT_MQ_HOST = '127.0.0.1'
$env:MEDSLOT_MQ_PORT = '45672'
$env:MEDSLOT_MQ_USER = 'medslot'
$env:MEDSLOT_MQ_PASSWORD = $mqPw

$argsList = @(
    '-jar', $jarPath,
    '--spring.profiles.active=identity,dev-openapi',
    '--server.address=127.0.0.1',
    "--server.port=$Port",
    '--medslot.db.schema=medslot',
    "--medslot.overload.redis.prefix=ms:int:${RunTag}:f19",
    "--medslot.waitlist.redis.namespace=ms:int:${RunTag}:wl",
    '--medslot.mq.host=127.0.0.1',
    '--medslot.mq.port=45672',
    '--medslot.mq.user=medslot',
    "--medslot.agent.ro-stream.mq-prefix=ms.int.${RunTag}.ro",
    "--medslot.mq.expiry-worker.queue-prefix=ms.int.${RunTag}.exp",
    "--medslot.waitlist.worker.queue-prefix=ms.int.${RunTag}.wl",
    "--medslot.incident.mq-namespace=ms.int.${RunTag}.inc",
    "--medslot.notice.queue=ms.int.${RunTag}.notice",
    '--medslot.agent.ro-stream.enabled=true',
    '--medslot.agent.patient-execution.enabled=true',
    '--medslot.agent.ro-stream.mq-enabled=true',
    '--medslot.mq.expiry-worker.enabled=true',
    '--medslot.waitlist.worker.enabled=true',
    '--medslot.incident.mq-enabled=true',
    '--medslot.notice.worker.enabled=true',
    '--medslot.observation.enabled=true',
    '--medslot.observation.writer.enabled=true',
    '--medslot.booking.expiry-sweep-ms=2000',
    '--medslot.fulfillment.delay-scan-interval-ms=3000',
    '--medslot.incident.worker-poll-ms=2000',
    '--medslot.agent.ro-stream.pg-scan-ms=1000',
    '--medslot.waitlist.worker.tick-ms=500'
)

if ($Foreground) {
    $proc = Start-Process -FilePath $javaExe -ArgumentList $argsList -WorkingDirectory $repoRoot -RedirectStandardOutput $absLog -RedirectStandardError $errLog -PassThru -NoNewWindow
    [IO.File]::WriteAllText($absPid, "$($proc.Id)")
    Write-Output "STARTED_PID=$($proc.Id) PORT=$Port DB=$DbName LOG=$absLog"
    $proc.WaitForExit()
    exit $proc.ExitCode
} else {
    $proc = Start-Process -FilePath $javaExe -ArgumentList $argsList -WorkingDirectory $repoRoot -RedirectStandardOutput $absLog -RedirectStandardError $errLog -PassThru -WindowStyle Hidden
    [IO.File]::WriteAllText($absPid, "$($proc.Id)")
    Write-Output "STARTED_PID=$($proc.Id) PORT=$Port DB=$DbName LOG=$absLog"
}
