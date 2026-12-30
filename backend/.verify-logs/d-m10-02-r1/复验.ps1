param([ValidateSet('Affected','Contracts','Components','HealthQuery')][string]$Scope='Affected')
$ErrorActionPreference='Stop'
$repoRoot=(Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
Push-Location $repoRoot
try {
 . ./scripts/Use-LocalPostgres.ps1
 $env:MEDSLOT_MQ_HOST='127.0.0.1'
 $env:MEDSLOT_MQ_PORT='45672'
 $env:MEDSLOT_MQ_USER='medslot'
 $env:MEDSLOT_MQ_PASSWORD=[IO.File]::ReadAllText((Join-Path $repoRoot 'deploy/.secrets/mq_password')).Trim()
 $cases=switch($Scope){
  'Contracts' {'OpenApiIT,AgentReadOnlyOpenApiEnabledIT,AgentPatientExecutionOpenApiIT,ProductionDocsIT'}
  'Components' {'ResourceSearchIT,PatientNotice01E2EIT#realMqWakeRedeliveryAndPgCompensation,RedisAdmission01IT,RedisReconnect02IT'}
  'HealthQuery' {'ObservationDisabledIT,TenantObservation02E2EIT#queueStatesStatisticsPaginationAndRetentionAreBoundedAndTenantScoped'}
  'Affected' { 'OutboxDeliveryStoreIT,OutboxPublisherRabbitIT,TransactionalOutboxIT,AgentPatientExecution06E2EIT#observationAgentRunToolResultAndCrossRunIsolation+r2_formAndAgentConfirmationBothDirections,AgentPatientExecutionDepGuardIT,AgentPatientExecutionOpenApiIT,AgentReadOnlyOpenApiEnabledIT,AgentReadOnlyStream05R2E2EIT#r2_A_onlineClaimSweepExcludesNullOriginAndLogoutAdvancesTerminalSeq+r2_B_unconditionalHttpTurns1000To1010AcceptRejectThirdPartyStaleAndControls+r2_D_sse32ConcurrentAnd33rdRejectedPlusOrdinaryBookingBaseline,ResourceSearchIT,PatientBooking01BIT#v3ConfirmLifecycleFaultRollbackReplayReceiptAndHistoryPagination,PatientBooking02IT#selfOverlapRescheduleFaultRollbacksPartialCancelAndFullCancelRebook,IdentityAuditAtomicityIT,ObservationMigrationIT,TenantObservation02E2EIT,OpenApiIT,ProductionDocsIT,OverloadGuard01E2EIT#controlledOrdinaryConnectionSaturationAndRealHoldConfirmation,RedisAdmission01IT,RedisReconnect02IT' }
 }
 # Wider quotas isolate fixtures from incidental rate limiting; quota-specific tests use their own values.
 & mvn -B -ntp -f backend/pom.xml -pl medslot-server -am verify -Ppostgres-it '-Dtest=HealthEndpointTest,AdmissionAlgorithmsTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dfailsafe.failIfNoSpecifiedTests=false' "-Dit.test=$cases" '-Dmedslot.mq.it=true' '-Dmedslot.notice.worker.enabled=false' '-Dmedslot.overload.user.capacity=1000' '-Dmedslot.overload.user.rate=1000' '-Dmedslot.overload.tenant.capacity=2000' '-Dmedslot.overload.tenant.rate=2000'
 if($LASTEXITCODE -ne 0){throw "Maven failed: exit $LASTEXITCODE"}
} finally {
 Remove-Item Env:MEDSLOT_MQ_PASSWORD -ErrorAction SilentlyContinue
 Pop-Location
}
