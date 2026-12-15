param(
    [uri]$BaseUri = 'http://127.0.0.1:8080',
    [string]$OutputPath = (Join-Path $PSScriptRoot '../contracts/http/接口定义.json')
)
$ErrorActionPreference='Stop'
if ($BaseUri.Scheme -notin @('http','https') -or $BaseUri.UserInfo) { throw 'Use an HTTP(S) base URI without credentials.' }
$apiUri=[uri]::new($BaseUri,'/v3/api-docs')
$response=Invoke-WebRequest -Uri $apiUri -Method Get -TimeoutSec 30 -UseBasicParsing
$buffer=[IO.MemoryStream]::new()
try {
    if ($response.RawContentStream.CanSeek) { $response.RawContentStream.Position=0 }
    $response.RawContentStream.CopyTo($buffer)
    $json=[Text.Encoding]::UTF8.GetString($buffer.ToArray())
} finally { $buffer.Dispose() }
$document=$json | ConvertFrom-Json
if (-not $document.openapi -or -not $document.paths) { throw 'Response is not an OpenAPI document.' }
$destination=[IO.Path]::GetFullPath($OutputPath)
[IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($destination)) | Out-Null
[IO.File]::WriteAllText($destination,$json,[Text.UTF8Encoding]::new($false))
Write-Output "OpenAPI exported: $destination"
