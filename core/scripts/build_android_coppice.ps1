param(
    [string[]]$Abis = @("arm64-v8a", "x86_64"),
    [ValidateSet("debug", "release")][string]$Profile = "release",
    [string]$AndroidSdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }),
    [string]$NdkRoot = $(if ($env:ANDROID_NDK_HOME) { $env:ANDROID_NDK_HOME } elseif ($env:ANDROID_NDK_ROOT) { $env:ANDROID_NDK_ROOT } else { "" })
)

$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path "$PSScriptRoot\..\..").Path
$CoppiceRoot = Join-Path $RepoRoot "core\vendor\coppice-client"
# Cargo and the copy below have to use the same one.
if (-not $env:CARGO_TARGET_DIR) { $env:CARGO_TARGET_DIR = Join-Path $CoppiceRoot "target" }
$OutJniLibs = Join-Path $RepoRoot "mobile\shared\src\androidMain\jniLibs"

if (-not $NdkRoot) {
    $ndkDir = Get-ChildItem (Join-Path $AndroidSdk "ndk") -Directory | Where-Object Name -Match "^\d+(\.\d+)+$" | Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
    if (-not $ndkDir) { throw "No Android NDK found under $AndroidSdk\ndk" }
    $NdkRoot = $ndkDir.FullName
}

$ToolchainBin = Join-Path $NdkRoot "toolchains\llvm\prebuilt\windows-x86_64\bin"
if (-not (Test-Path $ToolchainBin)) {
    throw "Android NDK LLVM bin directory not found at $ToolchainBin"
}

$RustToolchainCmake = (Join-Path $CoppiceRoot "mobile\android\rust-toolchain.cmake") -replace '\\', '/'
$NdkHomePosix = $NdkRoot -replace '\\', '/'

Write-Host "Using Android NDK: $NdkRoot"
Write-Host "Using Coppice root: $CoppiceRoot"

$abiMap = @{
    "arm64-v8a" = @{ Target = "aarch64-linux-android"; EnvSuffix = "aarch64_linux_android"; UpperSuffix = "AARCH64_LINUX_ANDROID" }
    "x86_64"    = @{ Target = "x86_64-linux-android";  EnvSuffix = "x86_64_linux_android";  UpperSuffix = "X86_64_LINUX_ANDROID" }
}

foreach ($abi in $Abis) {
    if (-not $abiMap.ContainsKey($abi)) { throw "Unsupported ABI: $abi" }
    $abiOutDir = Join-Path $OutJniLibs $abi
    $oldDir = Join-Path (Split-Path $OutJniLibs) ".jniLibs-old-$abi"
    # An earlier run was cut off between the two moves at the end.
    if ((Test-Path $oldDir) -and -not (Test-Path $abiOutDir)) { Move-Item $oldDir $abiOutDir }
    $info = $abiMap[$abi]
    $target = $info.Target
    $envSuffix = $info.EnvSuffix
    $upperSuffix = $info.UpperSuffix

    $clangCmd = Join-Path $ToolchainBin "${target}28-clang.cmd"
    $clangxxCmd = Join-Path $ToolchainBin "${target}28-clang++.cmd"
    $arExe = Join-Path $ToolchainBin "llvm-ar.exe"

    if (-not (Test-Path $clangCmd)) { throw "Missing compiler wrapper: $clangCmd" }

    Write-Host "`n=== Building coppice-mobile for $abi ($target) ===" -ForegroundColor Cyan

    $env:ANDROID_HOME = $AndroidSdk
    $env:ANDROID_NDK_HOME = $NdkHomePosix
    $env:COPPICE_ANDROID_ABI = $abi
    $env:CMAKE_GENERATOR = "Ninja"
    $env:CMAKE_TOOLCHAIN_FILE = $RustToolchainCmake
    Set-Item -Path "Env:CC_$envSuffix" -Value $clangCmd
    Set-Item -Path "Env:CXX_$envSuffix" -Value $clangxxCmd
    Set-Item -Path "Env:AR_$envSuffix" -Value $arExe
    Set-Item -Path "Env:CARGO_TARGET_${upperSuffix}_LINKER" -Value $clangCmd
    Set-Item -Path "Env:CARGO_TARGET_${upperSuffix}_RUSTFLAGS" -Value "-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"

    $cargoArgs = @("build", "--manifest-path", (Join-Path $CoppiceRoot "Cargo.toml"), "-p", "coppice-mobile", "--target", $target)
    if ($Profile -eq "release") { $cargoArgs += "--release" }

    & cargo @cargoArgs
    if ($LASTEXITCODE -ne 0) { throw "cargo build failed for $target" }

    $engineSo = Join-Path $env:CARGO_TARGET_DIR "$target\$Profile\libcoppice_mobile.so"
    if (-not (Test-Path $engineSo)) { throw "Expected built library missing: $engineSo" }

    # Both libraries are made here and only then replace the old ones, because the two only work together. On the same
    # disk, so that a move that fails halfway can't cost the old ones, and in a folder that no other run uses.
    $newDir = Join-Path (Split-Path $OutJniLibs) ".jniLibs-new-$abi-$PID"
    if (Test-Path $newDir) { Remove-Item -Recurse -Force $newDir }
    New-Item -ItemType Directory -Force -Path $newDir, $OutJniLibs | Out-Null

    $destEngineSo = Join-Path $newDir "libcoppice_mobile.so"
    Copy-Item -Force $engineSo $destEngineSo

    $destJniSo = Join-Path $newDir "libcoppice_mobile_jni.so"
    Write-Host "Linking libcoppice_mobile_jni.so for $abi..."

    $jniDir = Join-Path $CoppiceRoot "mobile\android\jni"
    $incDir = Join-Path $CoppiceRoot "include"

    & $clangCmd `
        -std=c11 -fPIC -shared `
        -Wall -Wextra -Werror `
        "-Wl,--no-undefined" "-Wl,-z,relro,-z,now" `
        "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384" `
        "-Wl,-soname,libcoppice_mobile_jni.so" `
        -I $incDir `
        (Join-Path $jniDir "coppice_mobile_jni.c") `
        (Join-Path $jniDir "coppice_android_keystore.c") `
        -L $newDir -lcoppice_mobile `
        -o $destJniSo

    if ($LASTEXITCODE -ne 0) { throw "JNI link failed for $abi" }

    # What they were built from and their hashes, for mobile/release/release.sh.
    $builtFrom = "$(git -C $CoppiceRoot rev-parse HEAD)"
    if ($LASTEXITCODE -ne 0) { throw "git can't read $CoppiceRoot" }
    $changes = git -C $CoppiceRoot status --porcelain
    if ($LASTEXITCODE -ne 0) { throw "git can't read the changes in $CoppiceRoot" }
    if ($changes) { $builtFrom += "-changed" }
    if ($Profile -ne "release") { $builtFrom += "-$Profile" }
    $lines = @($builtFrom) + @($destEngineSo, $destJniSo | ForEach-Object { (Get-FileHash -Algorithm SHA256 $_).Hash.ToLower() })
    [IO.File]::WriteAllText((Join-Path $newDir "built-from"), ($lines -join "`n") + "`n")

    # Built by build_android_quil.sh.
    foreach ($other in "libhaydn_quil_delivery.so", "quil-built-from") {
        $built = Join-Path $abiOutDir $other
        if (Test-Path $built) { Copy-Item $built $newDir }
    }

    if (Test-Path $oldDir) { Remove-Item -Recurse -Force $oldDir }
    if (Test-Path $abiOutDir) { Move-Item $abiOutDir $oldDir }
    try { Move-Item $newDir $abiOutDir }
    catch {
        if (Test-Path $oldDir) { Move-Item $oldDir $abiOutDir }
        throw
    }
    if (Test-Path $oldDir) { Remove-Item -Recurse -Force $oldDir }
    Get-ChildItem $abiOutDir | Format-Table Name, Length -AutoSize
}

Write-Host "`nAll requested Android Coppice native libraries built successfully!" -ForegroundColor Green
