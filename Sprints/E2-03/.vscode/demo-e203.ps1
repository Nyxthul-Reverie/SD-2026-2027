param(
    [Parameter(Mandatory)]
    [ValidateSet('lider', 'eventos', 'r1', 'r2', 'r3')]
    [string]$Modo,

    [ValidateRange(1, 2147483647)]
    [int]$SelagemMs = 2000
)

$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
$Host.UI.RawUI.WindowTitle = "E2-03 - $Modo"
$dadosLider = 'dados-lider'
$eventosLider = Join-Path $dadosLider 'eventos-lider.txt'

function Test-ConfiguracaoDiscord([string]$Nome) {
    if (-not [string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($Nome, 'Process'))) {
        return $true
    }
    if (-not (Test-Path -LiteralPath '.env' -PathType Leaf)) { return $false }
    $linha = Select-String -LiteralPath '.env' -Encoding UTF8 -CaseSensitive -Pattern ('^\s*(?:export\s+)?' + $Nome + '\s*=\s*(\S.*?)\s*$') |
        Select-Object -First 1
    return ($null -ne $linha -and $linha.Matches[0].Groups[1].Value -notmatch '^(""|\x27\x27)(\s*#.*)?$|^#')
}

function Read-ValorProtegido([string]$Mensagem) {
    $segredo = Read-Host $Mensagem -AsSecureString
    try {
        if ($null -eq $segredo -or $segredo.Length -eq 0) { throw 'Falta introduzir o valor.' }
        return [System.Net.NetworkCredential]::new('', $segredo).Password.Trim()
    } finally {
        if ($segredo) { $segredo.Dispose() }
    }
}

switch ($Modo) {
    'eventos' {
        Write-Host 'A acompanhar os novos eventos em dados-lider/eventos-lider.txt.'
        while (-not (Test-Path -LiteralPath $eventosLider -PathType Leaf)) {
            Start-Sleep -Milliseconds 500
        }
        Get-Content -LiteralPath $eventosLider -Encoding UTF8 -Tail 0 -Wait
        break
    }
    'lider' {
        $jar = 'target/tpf-lider-1.0-SNAPSHOT.jar'
        if (-not (Test-Path -LiteralPath $jar -PathType Leaf)) { throw 'JAR do lider em falta.' }
        if (Get-NetTCPConnection -State Listen -LocalPort 8765 -ErrorAction SilentlyContinue) {
            throw 'Porto 8765 ocupado. Confirma se a tarefa do lider ja esta em execucao.'
        }
        $tokenAnterior = $env:DISCORD_TOKEN
        $guildAnterior = $env:DISCORD_GUILD_ID
        try {
            if (-not (Test-ConfiguracaoDiscord 'DISCORD_TOKEN')) {
                $env:DISCORD_TOKEN = Read-ValorProtegido 'DISCORD_TOKEN do ArquivoBot (entrada mascarada)'
            }
            if (-not (Test-ConfiguracaoDiscord 'DISCORD_GUILD_ID')) {
                $idServidor = (Read-Host 'DISCORD_GUILD_ID do servidor SDT PROJETO FINAL').Trim()
                if ($idServidor -notmatch '^\d{17,20}$') { throw 'Usa o ID numerico do servidor Discord.' }
                $env:DISCORD_GUILD_ID = $idServidor
            }
            Write-Host "A arrancar o ArquivoBot com selagem em $SelagemMs ms."
            & java "-Dtpf.selagem=$SelagemMs" -jar $jar
            exit $LASTEXITCODE
        } finally {
            $env:DISCORD_TOKEN = $tokenAnterior
            $env:DISCORD_GUILD_ID = $guildAnterior
        }
    }
    default {
        $jar = 'tpf-replica/target/tpf-replica-1.0-SNAPSHOT.jar'
        if (-not (Test-Path -LiteralPath $jar -PathType Leaf)) { throw 'JAR da replica em falta.' }
        if (-not (Get-NetTCPConnection -State Listen -LocalPort 8765 -ErrorAction SilentlyContinue)) {
            throw 'Arranca primeiro o lider e confirma que o ArquivoBot responde no Discord.'
        }

        $registro = Join-Path $dadosLider 'replicas.txt'
        $registada = if (Test-Path -LiteralPath $registro -PathType Leaf) {
            Get-Content -LiteralPath $registro -Encoding UTF8 |
                Where-Object { $_.StartsWith("$Modo;", [StringComparison]::Ordinal) } |
                Select-Object -First 1
        }
        $chaves = "dados-$Modo/chaves"
        $publica = Join-Path $chaves 'publica.x509'
        $privada = Join-Path $chaves 'privada.pk8'
        if ($registada -or (Test-Path -LiteralPath $chaves)) {
            if (-not ((Test-Path -LiteralPath $publica -PathType Leaf) -and
                      (Test-Path -LiteralPath $privada -PathType Leaf))) {
                throw "Faltam as duas chaves esperadas para $Modo. Confirma a pasta original da replica."
            }
        }
        $url = 'ws://127.0.0.1:8765'
        $quota = @{ r1 = '8000000'; r2 = '2000000'; r3 = '4000000' }[$Modo]
        if ($registada) {
            $pubB64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes((Resolve-Path -LiteralPath $publica).Path))
            if ($pubB64 -cne ($registada -split ';', 2)[1]) {
                throw "A chave publica local de $Modo difere do registo do lider. Confirma os dados originais."
            }
            Write-Host "A reutilizar o registo e as chaves de $Modo."
            & java -jar $jar $Modo $url $quota
            exit $LASTEXITCODE
        }

        $tokenAnterior = $env:SDT_E203_TOKEN_REGISTO
        try {
            $env:SDT_E203_TOKEN_REGISTO = Read-ValorProtegido "Token de /replica-token para $Modo (entrada mascarada)"
            & java --class-path $jar --source 17 '.vscode/RegistarReplica.java' $Modo $url $quota
            exit $LASTEXITCODE
        } finally {
            $env:SDT_E203_TOKEN_REGISTO = $tokenAnterior
        }
    }
}
