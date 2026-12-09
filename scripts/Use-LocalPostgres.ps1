# Dot-source from the repository root before Maven migration/integration commands.
$ErrorActionPreference = 'Stop'
$env:MEDSLOT_DB_URL = "jdbc:postgresql://127.0.0.1:$(if ($env:PG_PORT) { $env:PG_PORT } else { '55432' })/medslot"
$env:MEDSLOT_DB_USER = 'medslot'
$env:MEDSLOT_DB_PASSWORD = [IO.File]::ReadAllText((Join-Path $PSScriptRoot '../deploy/.secrets/pg_password')).Trim()
