' 以完全隐藏的窗口启动 PowerShell 解压动画，避免闪现控制台黑框
' 用法: wscript.exe launch-loading.vbs "<flag路径>" "<ps1路径>"
If WScript.Arguments.Count < 2 Then WScript.Quit 1

Dim flagPath, scriptPath, psExe, cmd, shell
flagPath = WScript.Arguments(0)
scriptPath = WScript.Arguments(1)
psExe = WScript.CreateObject("WScript.Shell").ExpandEnvironmentStrings("%WINDIR%\System32\WindowsPowerShell\v1.0\powershell.exe")

cmd = """" & psExe & """ -NoProfile -STA -WindowStyle Hidden -ExecutionPolicy Bypass -File """ & scriptPath & """ -Flag """ & flagPath & """"

Set shell = WScript.CreateObject("WScript.Shell")
' 0 = 隐藏窗口, False = 不等待进程结束
shell.Run cmd, 0, False
