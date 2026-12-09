# Dot-source to load only the project's loopback RabbitMQ test connection.
$ErrorActionPreference = 'Stop'
$mqLocalPort = 55672
if ($env:MQ_PORT) {
    if (-not [int]::TryParse($env:MQ_PORT, [ref]$mqLocalPort) -or $mqLocalPort -lt 1 -or $mqLocalPort -gt 65535) {
        throw 'MQ_PORT must be an integer from 1 to 65535.'
    }
}
$mqLocalPassword = [IO.File]::ReadAllText((Join-Path $PSScriptRoot '../deploy/.secrets/mq_password')).Trim()
if ($mqLocalPassword -notmatch '^[0-9a-f]{64}$') {
    throw 'Invalid local RabbitMQ secret format; do not overwrite an initialized secret or volume.'
}
$env:MEDSLOT_MQ_HOST = '127.0.0.1'
$env:MEDSLOT_MQ_PORT = [string]$mqLocalPort
$env:MEDSLOT_MQ_USER = 'medslot'
$env:MEDSLOT_MQ_PASSWORD = $mqLocalPassword
Remove-Variable mqLocalPassword
