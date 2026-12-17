@echo off
chcp 65001 >nul
set "ELECTRON_RUN_AS_NODE="
cd /d "%~dp0"
echo.
echo   ================================
echo      手机同屏 - 正在启动
echo   ================================
echo.
if not exist "node_modules" (
  echo [1/2] 首次运行，正在安装依赖，请稍候...
  call npm install
  if errorlevel 1 (
    echo 依赖安装失败，请确认已安装 Node.js 18+ 并联网。
    pause
    exit /b 1
  )
)
echo [2/2] 启动中...
call npm start
pause
