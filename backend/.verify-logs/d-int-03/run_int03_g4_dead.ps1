$ErrorActionPreference = 'Stop'
$logDir = 'd:\Project\Internship\MedSlot\backend\.verify-logs\d-int-03'
$repoRoot = 'd:\Project\Internship\MedSlot'
$outLog = Join-Path $logDir '03-g4-dead-mq.log'
Start-Transcript -Path $outLog -Force | Out-Null

try {
    $prep = Get-Content (Join-Path $logDir 'g4-prepared.json') -Raw | ConvertFrom-Json
    $tid = $prep.tenantId
    Write-Output "=== G4 REAL DEAD -> RETRY -> DONE START hold=$($prep.holdId) ==="

    # 1. Start background psql holding EXCLUSIVE lock on medslot.patient_notification for up to 45s
    #    Use a flag file so we can release cleanly as soon as DEAD is reached.
    $releaseFlag = Join-Path $logDir 'g4-release-lock.flag'
    if (Test-Path $releaseFlag) { Remove-Item $releaseFlag -Force }
    $lockReadyFlag = Join-Path $logDir 'g4-lock-ready.flag'
    if (Test-Path $lockReadyFlag) { Remove-Item $lockReadyFlag -Force }

    $lockScript = {
        param($releaseFlag, $lockReadyFlag)
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = 'docker'
        $psi.Arguments = 'exec -i medslot-a-postgres-1 psql -v ON_ERROR_STOP=1 -U medslot -d ms_int_20261229_int01'
        $psi.RedirectStandardInput = $true
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $psi.UseShellExecute = $false
        $p = [System.Diagnostics.Process]::Start($psi)
        $p.StandardInput.WriteLine("BEGIN;")
        $p.StandardInput.WriteLine("LOCK TABLE medslot.patient_notification IN EXCLUSIVE MODE;")
        $p.StandardInput.WriteLine("SELECT 'LOCK_HELD_OK';")
        $p.StandardInput.Flush()
        while ($true) {
            $line = $p.StandardOutput.ReadLine()
            if ($null -eq $line -or $line -like '*LOCK_HELD_OK*') { break }
        }
        [IO.File]::WriteAllText($lockReadyFlag, 'READY')
        $deadline = (Get-Date).AddSeconds(60)
        while ((Get-Date) -lt $deadline -and -not (Test-Path $releaseFlag)) {
            Start-Sleep -Milliseconds 200
        }
        $p.StandardInput.WriteLine("ROLLBACK;")
        $p.StandardInput.WriteLine("\q")
        $p.StandardInput.Flush()
        $p.WaitForExit(5000) | Out-Null
        if (-not $p.HasExited) { $p.Kill() }
        return "LOCK_RELEASED"
    }
    $lockJob = Start-Job -ScriptBlock $lockScript -ArgumentList $releaseFlag, $lockReadyFlag

    for ($i = 0; $i -lt 40; $i++) {
        if (Test-Path $lockReadyFlag) { break }
        Start-Sleep -Milliseconds 200
    }
    if (-not (Test-Path $lockReadyFlag)) { throw "Failed to acquire EXCLUSIVE lock on patient_notification" }
    Write-Output "LOCK_EXCLUSIVE_ACQUIRED=OK"

    # 2. Fire real confirm -> produces AppointmentConfirmed outbox_event + notification_job
    python (Join-Path $logDir 'run_int03_g4.py') confirm
    if ($LASTEXITCODE -ne 0) { throw "G4 confirm failed" }
    $prep = Get-Content (Join-Path $logDir 'g4-prepared.json') -Raw | ConvertFrom-Json
    $apptId = $prep.appointmentId

    # Find exact event_id for this appointment
    $eventId = (docker exec medslot-a-postgres-1 psql -t -A -U medslot -d ms_int_20261229_int01 -c "SELECT event_id FROM outbox_event WHERE tenant_id='$tid' AND envelope->>'eventType'='AppointmentConfirmed' AND envelope->>'aggregateId'='$apptId' LIMIT 1;").Trim()
    if (-not $eventId) { throw "Could not find AppointmentConfirmed outbox_event for appt=$apptId" }
    Write-Output "G4_TARGET_EVENT_ID=$eventId"

    # 3. Cancel blocked INSERTs into patient_notification so Worker catches DataAccessException -> retries (2s + 10s) -> DEAD!
    $cancels = 0
    $deadReached = $false
    $pollDeadline = (Get-Date).AddSeconds(45)
    while ((Get-Date) -lt $pollDeadline) {
        $canceled = (docker exec medslot-a-postgres-1 psql -t -A -U medslot -d ms_int_20261229_int01 -c "SELECT count(*) FROM (SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE datname='ms_int_20261229_int01' AND pid <> pg_backend_pid() AND wait_event_type='Lock' AND query ILIKE '%patient_notification%' AND query NOT ILIKE '%pg_stat_activity%') t;").Trim()
        if ($canceled -match '^\d+$' -and [int]$canceled -gt 0) {
            $cancels += [int]$canceled
            Write-Output "CANCELED_BLOCKED_SQL count=$canceled total=$cancels at=$(Get-Date -Format 'HH:mm:ss.fff')"
        }
        $jobState = (docker exec medslot-a-postgres-1 psql -t -A -U medslot -d ms_int_20261229_int01 -c "SELECT state || '|' || attempts || '|' || coalesce(reason_code,'') || '|' || fence || '|' || coalesce(owner,'') FROM notification_job WHERE tenant_id='$tid' AND event_id='$eventId';").Trim()
        if ($jobState -like 'DEAD|*') {
            Write-Output "G4_JOB_REACHED_DEAD state=$jobState cancels=$cancels"
            $deadReached = $true
            break
        }
        Start-Sleep -Milliseconds 300
    }

    # 4. Always release lock cleanly!
    [IO.File]::WriteAllText($releaseFlag, 'RELEASE')
    Wait-Job $lockJob -Timeout 10 | Out-Null
    $lockRes = Receive-Job $lockJob
    Remove-Job $lockJob -Force
    Write-Output "LOCK_CLEANUP=$lockRes"

    if (-not $deadReached) {
        $finalSt = (docker exec medslot-a-postgres-1 psql -t -A -U medslot -d ms_int_20261229_int01 -c "SELECT state || '|' || attempts || '|' || coalesce(reason_code,'') || '|' || fence FROM notification_job WHERE tenant_id='$tid' AND event_id='$eventId';").Trim()
        throw "Job did not reach DEAD in time; state=$finalSt cancels=$cancels"
    }

    # 5. Call ADMIN retry HTTP + verify real delivery DONE + second retry 409
    python (Join-Path $logDir 'run_int03_g4.py') retry
    if ($LASTEXITCODE -ne 0) { throw "G4 retry verification failed" }

    # 6. Duplicate AMQP delivery dedup check on ms.int.20261229_int01.notice
    Write-Output "=== G4 DUPLICATE AMQP DELIVERY & INBOX DEDUP ==="
    $envJson = docker exec medslot-a-postgres-1 psql -t -A -U medslot -d ms_int_20261229_int01 -c "SELECT envelope::text FROM outbox_event WHERE event_id='$eventId';"
    $envFile = Join-Path $logDir 'g4-dup-envelope.json'
    [IO.File]::WriteAllText($envFile, $envJson.Trim(), (New-Object System.Text.UTF8Encoding($false)))
    $beforeInbox = (docker exec medslot-a-postgres-1 psql -t -A -U medslot -d ms_int_20261229_int01 -c "SELECT count(*) FROM inbox_event WHERE tenant_id='$tid' AND consumer_id='patient-notice-v1' AND event_id='$eventId';").Trim()
    $beforeNotif = (docker exec medslot-a-postgres-1 psql -t -A -U medslot -d ms_int_20261229_int01 -c "SELECT count(*) FROM patient_notification WHERE tenant_id='$tid' AND event_id='$eventId';").Trim()
    $amqpJar = "$env:USERPROFILE\.m2\repository\com\rabbitmq\amqp-client\5.25.0\amqp-client-5.25.0.jar"
    $pwFile = Join-Path $repoRoot 'deploy\.secrets\mq_password'
    & 'C:\Program Files\Java\jdk-21\bin\java.exe' -cp "$logDir;$amqpJar" PublishDup 'ms.int.20261229_int01.notice.exchange' 'notice' $envFile $pwFile 3
    if ($LASTEXITCODE -ne 0) { throw "PublishDup failed" }
    Start-Sleep -Seconds 3
    $afterInbox = (docker exec medslot-a-postgres-1 psql -t -A -U medslot -d ms_int_20261229_int01 -c "SELECT count(*) FROM inbox_event WHERE tenant_id='$tid' AND consumer_id='patient-notice-v1' AND event_id='$eventId';").Trim()
    $afterNotif = (docker exec medslot-a-postgres-1 psql -t -A -U medslot -d ms_int_20261229_int01 -c "SELECT count(*) FROM patient_notification WHERE tenant_id='$tid' AND event_id='$eventId';").Trim()
    $qStatus = (docker exec medslot-mq-a-rabbitmq-1 rabbitmqctl list_queues name messages consumers | Select-String 'ms\.int\.20261229_int01\.notice\b').ToString().Trim()
    Write-Output "DEDUP_CHECK inbox=$beforeInbox->$afterInbox notif=$beforeNotif->$afterNotif queue=$qStatus"
    if ($afterInbox -ne '1' -or $afterNotif -ne '1') { throw "Duplicate delivery violated inbox/notification uniqueness!" }
    Write-Output "=== G4 AMQP CONNECTIONS ==="
    docker exec medslot-mq-a-rabbitmq-1 rabbitmqctl list_connections user name state
    Write-Output "=== D-INT-03 GROUP 4 ALL PASS ==="
} finally {
    Stop-Transcript | Out-Null
}
