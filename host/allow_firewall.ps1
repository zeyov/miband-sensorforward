#Requires -RunAsAdministrator
<#
.SYNOPSIS
    放行 Sensor Forward 上位机的 Windows 防火墙入站端口（专用/域网络）。
.EXAMPLE
    右键“以管理员身份运行”，或在管理员 PowerShell 中执行：
        powershell -ExecutionPolicy Bypass -File host\allow_firewall.ps1
        powershell -ExecutionPolicy Bypass -File host\allow_firewall.ps1 -Port 9000
#>
param([int]$Port = 9000)

$ErrorActionPreference = "Stop"
foreach ($proto in @("TCP", "UDP")) {
    $name = "Sensor Forward Host $proto $Port"
    $existing = Get-NetFirewallRule -DisplayName $name -ErrorAction SilentlyContinue
    if ($existing) {
        Write-Host "规则已存在：$name"
        continue
    }
    New-NetFirewallRule `
        -DisplayName $name `
        -Direction Inbound `
        -Action Allow `
        -Protocol $proto `
        -LocalPort $Port `
        -Profile Private, Domain | Out-Null
    Write-Host "已添加入站放行规则：$name（Private / Domain）"
}
Write-Host "完成。现在重新在手机上位机/上位机中连接即可。"
