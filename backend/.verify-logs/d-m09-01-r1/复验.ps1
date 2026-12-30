$ErrorActionPreference='Stop'
Set-Location (Resolve-Path (Join-Path $PSScriptRoot '../../..'))
. ./scripts/Use-LocalPostgres.ps1
$env:MEDSLOT_MQ_HOST='127.0.0.1'
$env:MEDSLOT_MQ_PORT='45672'
$env:MEDSLOT_MQ_USER='medslot'
$env:MEDSLOT_MQ_PASSWORD=[IO.File]::ReadAllText((Join-Path $PWD 'deploy/.secrets/mq_password')).Trim()
$bundle=Join-Path $PWD 'backend/.verify-logs/d-m08-08-r1/deepseek-replay-bundle.json'
$cases='PatientNotificationMigrationIT,PatientNotice01E2EIT,Waitlist02IT#changeWaitlistFullLifecycle_deltaConservation_bypass409_faultRollback_expiry_and_baselineLinkage+notificationNewOfferExpiryKeepsHistoricalInvitationSafe,RecoveryPublish03BR2E2EIT#realPgTwoWaySwapAndThreeWayCycleWithZeroSpuriousRelease,AppDrivenWaitlistWorkerIT,AgentModelExtractionReplay08E2EIT#replayRealSampledBundleWhenPropertyProvided,OpenApiIT#generatedContractAndSecurity,AgentReadOnlyOpenApiEnabledIT,AgentPatientExecutionOpenApiIT,AgentPatientExecutionDepGuardIT,ProductionDocsIT,Fulfillment01IT#fixedBufferAbsorptionVsSpillover_multiSourceImpact_and_paginationOver256RestartResume'
mvn -B -ntp -f backend/pom.xml -pl medslot-server -am verify -Ppostgres-it '-Dtest=PatientNoticeDecisionTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dfailsafe.failIfNoSpecifiedTests=false' '-Dmedslot.notice.worker.enabled=false' '-Dmedslot.mq.it=true' "-Dmedslot.replay.realBundle=$bundle" "-Dit.test=$cases"
exit $LASTEXITCODE
