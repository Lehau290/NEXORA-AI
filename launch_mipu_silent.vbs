Set WshShell = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
appDir = fso.GetParentFolderName(WScript.ScriptFullName) & "\"
WshShell.CurrentDirectory = appDir
If fso.FileExists(appDir & ".venv\Scripts\pythonw.exe") Then
    WshShell.Run """" & appDir & ".venv\Scripts\pythonw.exe"" """ & appDir & "siri_desktop_daemon.py""", 0, False
Else
    WshShell.Run "pythonw """ & appDir & "siri_desktop_daemon.py""", 0, False
End If
