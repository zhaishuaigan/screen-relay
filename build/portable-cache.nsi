!include "common.nsh"
!include "extractAppPackage.nsh"

!define CACHE_ID "{{CACHE_ID}}"

CRCCheck off
WindowIcon Off
AutoCloseWindow True
RequestExecutionLevel ${REQUEST_EXECUTION_LEVEL}

Var /GLOBAL CACHE_DIR
Var /GLOBAL CACHE_MARKER
Var /GLOBAL LOCK_FILE
Var /GLOBAL LOADING_FLAG

Function .onInit
  !ifndef SPLASH_IMAGE
    SetSilent silent
  !endif

  !insertmacro check64BitAndSetRegView
FunctionEnd

Function .onGUIInit
  InitPluginsDir

  !ifdef SPLASH_IMAGE
    File /oname=$PLUGINSDIR\splash.bmp "${SPLASH_IMAGE}"
    BgImage::SetBg $PLUGINSDIR\splash.bmp
    BgImage::Redraw
  !endif
FunctionEnd

Function StartLoadingUi
  SetOutPath $PLUGINSDIR
  File /oname=$PLUGINSDIR\phone-screen-loading.ps1 "${BUILD_RESOURCES_DIR}\phone-screen-loading.ps1"
  File /oname=$PLUGINSDIR\launch-loading.vbs "${BUILD_RESOURCES_DIR}\launch-loading.vbs"

  StrCpy $LOADING_FLAG "$PLUGINSDIR\phone-screen-loading.flag"
  FileOpen $R1 "$LOADING_FLAG" w
  FileWrite $R1 "1"
  FileClose $R1

  ; 通过 wscript 以隐藏窗口方式启动 PowerShell，避免控制台黑框闪现
  Exec '"$WINDIR\System32\wscript.exe" "$PLUGINSDIR\launch-loading.vbs" "$LOADING_FLAG" "$PLUGINSDIR\phone-screen-loading.ps1"'
FunctionEnd

Function StopLoadingUi
  Delete "$LOADING_FLAG"
FunctionEnd

Section
  CreateDirectory "$LOCALAPPDATA\PhoneScreenMirror\runtime"
  StrCpy $CACHE_DIR "$LOCALAPPDATA\PhoneScreenMirror\runtime\${CACHE_ID}"
  StrCpy $CACHE_MARKER "$CACHE_DIR\ready-${VERSION}.marker"
  StrCpy $LOCK_FILE "$LOCALAPPDATA\PhoneScreenMirror\runtime\${CACHE_ID}.lock"

  ; 等待正在解压的进程完成，避免多个实例同时写入同一缓存目录
  StrCpy $R2 0
  waitForLock:
    IfFileExists "$LOCK_FILE" 0 lockReady
    Sleep 200
    IntOp $R2 $R2 + 1
    IntCmp $R2 150 lockTimeout waitForLock waitForLock
    Goto lockReady
  lockTimeout:
    Delete "$LOCK_FILE"
  lockReady:
    FileOpen $R1 "$LOCK_FILE" w
    FileWrite $R1 "1"
    FileClose $R1

  IfFileExists "$CACHE_MARKER" markerFound markerMissing

  markerFound:
    IfFileExists "$CACHE_DIR\${APP_EXECUTABLE_FILENAME}" cacheReady markerMissing

  markerMissing:
    RMDir /r "$CACHE_DIR"
    CreateDirectory "$CACHE_DIR"

    Call StartLoadingUi

    SetOutPath "$CACHE_DIR"
    !ifdef APP_DIR_64
      !ifdef APP_DIR_ARM64
        !ifdef APP_DIR_32
          ${if} ${IsNativeARM64}
            File /r "${APP_DIR_ARM64}\*.*"
          ${elseif} ${RunningX64}
            File /r "${APP_DIR_64}\*.*"
          ${else}
            File /r "${APP_DIR_32}\*.*"
          ${endIf}
        !else
          ${if} ${IsNativeARM64}
            File /r "${APP_DIR_ARM64}\*.*"
          ${else}
            File /r "${APP_DIR_64}\*.*"
          ${endIf}
        !endif
      !else
        !ifdef APP_DIR_32
          ${if} ${RunningX64}
            File /r "${APP_DIR_64}\*.*"
          ${else}
            File /r "${APP_DIR_32}\*.*"
          ${endIf}
        !else
          File /r "${APP_DIR_64}\*.*"
        !endif
      !endif
    !else
      !ifdef APP_DIR_32
        File /r "${APP_DIR_32}\*.*"
      !else
        !insertmacro extractEmbeddedAppPackage
      !endif
    !endif

    FileOpen $R1 "$CACHE_MARKER" w
    FileWrite $R1 "version=${VERSION}|build=${CACHE_ID}"
    FileClose $R1

    Call StopLoadingUi
    Delete "$LOCK_FILE"
    Goto launchApp

  cacheReady:
    Delete "$LOCK_FILE"

  launchApp:
    System::Call 'Kernel32::SetEnvironmentVariable(t, t)i ("PORTABLE_EXECUTABLE_DIR", "$EXEDIR").r0'
    System::Call 'Kernel32::SetEnvironmentVariable(t, t)i ("PORTABLE_EXECUTABLE_FILE", "$EXEPATH").r0'
    System::Call 'Kernel32::SetEnvironmentVariable(t, t)i ("PORTABLE_EXECUTABLE_APP_FILENAME", "${APP_FILENAME}").r0'
    ${StdUtils.GetAllParameters} $R0 0

    !ifdef SPLASH_IMAGE
      BgImage::Destroy
    !endif

    ExecWait '"$CACHE_DIR\${APP_EXECUTABLE_FILENAME}" $R0' $0
    SetErrorLevel $0

    SetOutPath $EXEDIR
SectionEnd
