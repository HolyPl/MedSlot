# Creates a new local test secret once; never replaces an existing secret.
$ErrorActionPreference = 'Stop'
$mqSecretDirectory = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../deploy/.secrets'))
$mqSecretFile = Join-Path $mqSecretDirectory 'mq_password'
if (Test-Path -LiteralPath $mqSecretFile) {
    throw 'RabbitMQ secret already exists. Keep it; do not reset an initialized volume.'
}
[IO.Directory]::CreateDirectory($mqSecretDirectory) | Out-Null
$mqRandomBytes = New-Object byte[] 32
$mqRandom = [Security.Cryptography.RandomNumberGenerator]::Create()
try { $mqRandom.GetBytes($mqRandomBytes) } finally { $mqRandom.Dispose() }
$mqSecretBytes = [Text.Encoding]::ASCII.GetBytes(([BitConverter]::ToString($mqRandomBytes)).Replace('-', '').ToLowerInvariant())
$mqFileStream = [IO.File]::Open($mqSecretFile, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
try { $mqFileStream.Write($mqSecretBytes, 0, $mqSecretBytes.Length) } finally { $mqFileStream.Dispose() }
[Array]::Clear($mqRandomBytes, 0, $mqRandomBytes.Length)
[Array]::Clear($mqSecretBytes, 0, $mqSecretBytes.Length)
