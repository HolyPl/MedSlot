param()
$ErrorActionPreference = 'Stop'
# Caller selects JDK21. Existing A0-S03 cached dependencies are reused; no host configuration changes.
$repo = Split-Path $PSScriptRoot -Parent
$module = Join-Path $repo 'backend/medslot-domain'
$cache = Join-Path $env:USERPROFILE '.m2/repository'
$dependencies = @(
    'org/junit/jupiter/junit-jupiter-api/5.12.2/junit-jupiter-api-5.12.2.jar',
    'org/junit/jupiter/junit-jupiter-engine/5.12.2/junit-jupiter-engine-5.12.2.jar',
    'org/junit/platform/junit-platform-commons/1.12.2/junit-platform-commons-1.12.2.jar',
    'org/junit/platform/junit-platform-engine/1.12.2/junit-platform-engine-1.12.2.jar',
    'org/junit/platform/junit-platform-launcher/1.12.2/junit-platform-launcher-1.12.2.jar',
    'org/opentest4j/opentest4j/1.3.0/opentest4j-1.3.0.jar',
    'org/apiguardian/apiguardian-api/1.1.2/apiguardian-api-1.1.2.jar'
)
$classes = Join-Path $module ('target/reference-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force $classes | Out-Null
$jars = foreach ($relative in $dependencies) {
    $source = Join-Path $cache $relative
    if (-not (Test-Path -LiteralPath $source)) { throw "Required cached test dependency missing: $relative. Use shared Maven dependency setup." }
    $dest = Join-Path $classes (Split-Path $relative -Leaf)
    Copy-Item -LiteralPath $source -Destination $dest
    $dest
}
$classPath = $jars -join [IO.Path]::PathSeparator
$sources = @(Get-ChildItem (Join-Path $module 'src/main/java/com/medslot/domain/availability') -Filter '*.java' | ForEach-Object FullName)
$sources += @(Get-ChildItem (Join-Path $module 'src/test/java/com/medslot/domain/availability') -Filter '*.java' | ForEach-Object FullName)
$sources += Join-Path $PSScriptRoot 'AvailabilityTestLauncher.java'
& javac --release 21 -encoding UTF-8 -cp $classPath -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw "javac failed: $LASTEXITCODE" }
& java -cp "$classes$([IO.Path]::PathSeparator)$classPath" AvailabilityTestLauncher
if ($LASTEXITCODE -ne 0) { throw "JUnit reference suite failed: $LASTEXITCODE" }
