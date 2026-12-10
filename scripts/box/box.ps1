<#
.SYNOPSIS
  Runs a local bash script inside CT132 (Proxmox `pct exec 132`) and prints its output.
.EXAMPLE
  .\scripts\box\box.ps1 -ScriptFile .\scripts\box\census.sh
  .\scripts\box\box.ps1 -ScriptFile .\scripts\box\backup-db.sh -Vars NAME=s26-foo,ROLLBACK_TAG=rollback-abc1234
.NOTES
  Root password = SUDO_PASSWORD in the repo's .env (never committed). The script body
  travels base64-encoded; -Vars values become `export K=V` lines prepended to it.
#>
param(
  [Parameter(Mandatory)][string]$ScriptFile,
  [string[]]$Vars = @(),
  [int]$Timeout = 300,
  [string]$PveHost = '192.168.86.87'
)
$ErrorActionPreference = 'Stop'
Import-Module Posh-SSH
$envFile = Join-Path $PSScriptRoot '..\..\.env'
$pw = (Get-Content $envFile | Where-Object { $_ -match '^\s*SUDO_PASSWORD\s*=' } | Select-Object -First 1) -replace '^\s*SUDO_PASSWORD\s*=\s*"?([^"]*)"?\s*$', '$1'
if (-not $pw) { throw "SUDO_PASSWORD not found in $envFile" }
$prefix = ''
foreach ($kv in $Vars) {
  if ($kv -notmatch '^[A-Z_][A-Z0-9_]*=[A-Za-z0-9._:/-]*$') { throw "bad -Vars entry '$kv' (KEY=value, safe chars only)" }
  $prefix += "export $kv`n"
}
$cred = New-Object System.Management.Automation.PSCredential('root', (ConvertTo-SecureString $pw -AsPlainText -Force))
$s = New-SSHSession -ComputerName $PveHost -Credential $cred -AcceptKey -ErrorAction Stop
try {
  $body = $prefix + ([IO.File]::ReadAllText((Resolve-Path $ScriptFile)) -replace "`r`n", "`n")
  $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($body))
  $r = Invoke-SSHCommand -SessionId $s.SessionId -Command "pct exec 132 -- bash -lc 'echo $b64 | base64 -d | bash'" -TimeOut $Timeout
  $r.Output
  if ($r.Error) { "STDERR: $($r.Error)" }
  "EXIT: $($r.ExitStatus)"
} finally { Remove-SSHSession -SessionId $s.SessionId | Out-Null }
