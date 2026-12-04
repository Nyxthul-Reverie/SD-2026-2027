param(
    [ValidateRange(1, 9223372036854775807L)]
    [long]$LSN,

    [ValidateRange(1, 2147483647)]
    [int]$SelagemMs = 2000
)

$ErrorActionPreference = 'Stop'
$raiz = $PSScriptRoot
$arranque = Join-Path $raiz '.vscode\demo-e203.ps1'
$eventos = Join-Path $raiz 'dados-lider\eventos-lider.txt'
$catalogo = Join-Path $raiz 'dados-lider\catalogo.txt'
$registo = Join-Path $raiz 'dados-lider\replicas.txt'
$replicas = @('r1', 'r2', 'r3')
$padraoArranque = '(?i)\s-File\s+"?' + [regex]::Escape($arranque) + '"?\s+-Modo\s+"?{0}"?(?=\s|$)'

function Test-TerminalDemo([string]$Modo, [uint32]$IdProcesso = 0) {
    $padrao = $padraoArranque -f $Modo
    $filtro = "Name = 'powershell.exe'"
    if ($IdProcesso) { $filtro += " AND ProcessId = $IdProcesso" }
    $processos = Get-CimInstance Win32_Process -Filter $filtro
    return [bool]($processos | Where-Object {
        $_.CommandLine -and $_.CommandLine.Replace('/', '\') -match $padrao
    } | Select-Object -First 1)
}

function Get-PropriedadesJava($Processo) {
    $propriedades = @{}
    if (-not $Processo.ExecutablePath) { return $propriedades }
    $jcmd = Join-Path (Split-Path -Parent $Processo.ExecutablePath) 'jcmd.exe'
    if (-not (Test-Path -LiteralPath $jcmd -PathType Leaf)) { return $propriedades }

    # Consulta so as propriedades que identificam a pasta e a selagem da JVM.
    try {
        & $jcmd $Processo.ProcessId VM.system_properties 2>$null | ForEach-Object {
            if ($_ -cmatch '^(user\.dir|tpf\.dados|tpf\.selagem)=(.*)$') {
                $propriedades[$Matches[1]] = [regex]::Unescape($Matches[2])
            }
        }
    } catch {
        return @{}
    }
    return $propriedades
}

function Get-LiderDemo {
    $portas = @(Get-NetTCPConnection -LocalPort 8765 -State Listen -ErrorAction SilentlyContinue)
    if ($portas.Count -eq 0) { return }

    $donos = @($portas.OwningProcess | Sort-Object -Unique)
    if ($donos.Count -ne 1) { throw 'O porto 8765 tem varios processos. Confirma o lider em execucao.' }
    $processo = Get-CimInstance Win32_Process -Filter "ProcessId = $($donos[0])"
    if (-not $processo -or $processo.CommandLine -notmatch 'tpf-lider-1\.0-SNAPSHOT\.jar') {
        throw "O porto 8765 esta ocupado pelo processo $($donos[0]). Liberta-o para arrancar o ArquivoBot."
    }

    $opcoes = Get-PropriedadesJava $processo
    $pasta = $opcoes['user.dir']
    if ($pasta -and $pasta -ne $raiz) {
        throw "Ja existe um ArquivoBot na pasta '$pasta'. Para usar este projeto E2-03, termina esse bot no terminal dele e corre novamente o guiao."
    }
    if (-not $pasta -and -not (Test-TerminalDemo 'lider' $processo.ParentProcessId)) {
        throw 'O ArquivoBot ja ocupa o porto 8765, mas a pasta de arranque ficou por confirmar. Termina esse bot no terminal dele e corre novamente o guiao.'
    }
    $dados = $opcoes['tpf.dados']
    if ($dados) {
        if (-not [IO.Path]::IsPathRooted($dados)) { $dados = Join-Path $raiz $dados }
        if ([IO.Path]::GetFullPath($dados) -ne (Join-Path $raiz 'dados-lider')) {
            throw "O bot activo usa '$dados'. Para esta demo, arranca-o com a pasta dados-lider deste projeto."
        }
    }
    $tempo = 5000
    if ($opcoes['tpf.selagem']) { $tempo = [int]$opcoes['tpf.selagem'] }
    elseif (-not $pasta -and $processo.CommandLine -match '-Dtpf\.selagem=(\d+)') { $tempo = [int]$Matches[1] }
    [pscustomobject]@{Id = $donos[0]; SelagemMs = $tempo}
}

function Test-ReplicaEmExecucao([string]$Modo) {
    $padrao = '(?:tpf-replica-1\.0-SNAPSHOT\.jar|RegistarReplica\.java)"?\s+"?{0}"?\s+"?ws://127\.0\.0\.1:8765(?=["/\s]|$)' -f $Modo
    $processos = Get-CimInstance Win32_Process -Filter "Name = 'java.exe'"
    foreach ($processo in $processos) {
        if ($processo.CommandLine -match $padrao -and
            (Get-PropriedadesJava $processo)['user.dir'] -eq $raiz) {
            return $true
        }
    }
    return $false
}

function Open-TerminalDemo([string]$Modo) {
    if (Test-TerminalDemo $Modo) {
        Write-Host "Terminal $Modo ja aberto. Usa essa janela."
        return
    }
    if ($Modo -in $replicas -and (Test-ReplicaEmExecucao $Modo)) {
        Write-Host "A reutilizar a replica $Modo que ja estava em execucao nesta pasta."
        return
    }
    $argumentos = '-NoLogo -NoProfile -NoExit -ExecutionPolicy Bypass -File "{0}" -Modo {1}' -f $arranque, $Modo
    if ($Modo -eq 'lider') { $argumentos += " -SelagemMs $SelagemMs" }
    $powershell = (Get-Command powershell.exe -CommandType Application).Source
    Start-Process -FilePath $powershell -ArgumentList $argumentos -WorkingDirectory $raiz -WindowStyle Normal
}

function Read-LinhasDemo([string]$Caminho) {
    # O ficheiro pode ainda nao existir ou estar a ser substituido atomicamente.
    Get-Content -LiteralPath $Caminho -Encoding UTF8 -ErrorAction SilentlyContinue
}

function Get-ChunkDoLSN([string[]]$Linhas, [long]$Numero) {
    foreach ($linha in $Linhas) {
        if ($linha -match ';SELADO;chunkId=(?<id>[a-f0-9]{64}),de=(?<de>\d+),ate=(?<ate>\d+),bytes=\d+$' -and
            $Numero -ge [long]$Matches['de'] -and $Numero -le [long]$Matches['ate']) {
            return $Matches['id']
        }
    }
}

function Show-ChunkDemo([long]$Numero, [int]$TempoSelagem = $SelagemMs) {
    $limite = (Get-Date).AddSeconds([Math]::Max(30.0, $TempoSelagem / 1000 + 20))
    $mostradas = 0
    $chunkId = $null
    $entrada = $null
    Write-Host "A procurar a selagem do LSN $Numero..."
    do {
        $linhas = @(Read-LinhasDemo $eventos)
        if (-not $chunkId) {
            $chunkId = Get-ChunkDoLSN $linhas $Numero
        }
        if ($chunkId) {
            $doChunk = @($linhas | Where-Object { $_.Contains($chunkId) })
            if ($doChunk.Count -gt $mostradas) {
                $doChunk | Select-Object -Skip $mostradas | ForEach-Object { Write-Host $_ }
                $mostradas = $doChunk.Count
            }
            $entrada = Read-LinhasDemo $catalogo |
                Where-Object { $_.StartsWith("$chunkId;", [StringComparison]::Ordinal) } |
                Select-Object -First 1
            if ($entrada) {
                $campos = $entrada -split ';', 6
                $copias = $campos[4] -split ','
                $confirmadas = @($replicas | Where-Object {
                    $_ -in $copias -and ($doChunk -match ";ACK $chunkId $_$")
                })
                if ($campos[5] -eq 'DURAVEL' -and $confirmadas.Count -eq $replicas.Count) {
                    Write-Host ""
                    Write-Host 'Confirmado: DURAVEL com tres copias. Linha de dados-lider/catalogo.txt:'
                    Write-Host $entrada
                    return
                }
            }
        }
        Start-Sleep -Milliseconds 350
    } while ((Get-Date) -lt $limite)

    if ($entrada) {
        Write-Host 'Ultima linha observada em dados-lider/catalogo.txt:'
        Write-Host $entrada
    }
    Write-Warning "O LSN $Numero ainda nao foi confirmado como DURAVEL com tres copias."
    Write-Host "Para voltar a consultar: .\correr-e2-03.ps1 -LSN $Numero"
}

if ($PSBoundParameters.ContainsKey('LSN')) {
    Show-ChunkDemo $LSN
    return
}

Get-Command java -ErrorAction Stop | Out-Null
foreach ($ficheiro in @($arranque, (Join-Path $raiz 'target\tpf-lider-1.0-SNAPSHOT.jar'),
        (Join-Path $raiz 'tpf-replica\target\tpf-replica-1.0-SNAPSHOT.jar'))) {
    if (-not (Test-Path -LiteralPath $ficheiro -PathType Leaf)) {
        throw "Ficheiro necessario em falta: $ficheiro"
    }
}

Write-Host 'Discord: SDT PROJETO FINAL > #arquivo > ArquivoBot'
Write-Host 'Cola os tokens apenas nos pedidos mascarados das janelas dos processos.'
$lider = Get-LiderDemo
if ($lider) {
    Write-Host "A reutilizar o ArquivoBot desta pasta (PID $($lider.Id), selagem em $($lider.SelagemMs) ms)."
} else {
    Write-Host ('Comando do ArquivoBot: java "-Dtpf.selagem={0}" -jar .\target\tpf-lider-1.0-SNAPSHOT.jar' -f $SelagemMs)
    Open-TerminalDemo 'lider'
    Write-Host 'No terminal do lider, preenche DISCORD_TOKEN e DISCORD_GUILD_ID se forem pedidos.'
}
Open-TerminalDemo 'eventos'
[void](Read-Host 'Assim que o ArquivoBot responder a /estado em #arquivo, carrega Enter')
$lider = Get-LiderDemo
if (-not $lider) {
    throw 'O lider ainda nao esta a escutar no porto 8765. Verifica a janela do lider e volta a correr o script.'
}

foreach ($id in $replicas) {
    $inscricao = Read-LinhasDemo $registo | Where-Object {
        $_.StartsWith("$id;", [StringComparison]::Ordinal)
    } | Select-Object -First 1
    Open-TerminalDemo $id
    if (-not $inscricao) {
        Write-Host "Em #arquivo, usa /replica-token com o papel admin-arquivo."
        Write-Host "Gera um token novo para $id e cola-o no pedido mascarado da janela $id."
        [void](Read-Host "Depois de introduzires o token de $id na janela certa, carrega Enter aqui")
    }
}

[void](Read-Host 'Executa /estado em #arquivo. Quando r1, r2 e r3 estiverem VIVA, carrega Enter')
$ultimoLSN = 0L
foreach ($linha in (Read-LinhasDemo $eventos)) {
    if ($linha -match ';REGISTO;lsn=(\d+)$') { $ultimoLSN = [long]$Matches[1] }
}

Write-Host 'Em #arquivo, executa uma vez /registar texto:Demo E2-03.'
$numero = 0L
do {
    $resposta = Read-Host 'Escreve apenas o numero do LSN devolvido pelo bot'
    $valido = [long]::TryParse($resposta, [ref]$numero) -and $numero -gt $ultimoLSN
    if (-not $valido) {
        Write-Warning "Indica o LSN do novo registo. O ultimo LSN observado era $ultimoLSN."
    }
} until ($valido)

Show-ChunkDemo $numero $lider.SelagemMs
Write-Host 'As janelas do lider, das replicas e dos eventos continuam disponiveis.'
