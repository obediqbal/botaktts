param(
    [Parameter(Mandatory)] [string]$AppImage,
    [Parameter(Mandatory)] [string]$OutputFile,
    [string]$EnigmaConsole
)

$ErrorActionPreference = 'Stop'

if (!$EnigmaConsole) {
    $EnigmaConsole = (Get-Command enigmavbconsole.exe -CommandType Application -ErrorAction SilentlyContinue).Source
}
if (!$EnigmaConsole) {
    $EnigmaConsole = Join-Path ${env:ProgramFiles(x86)} 'Enigma Virtual Box\enigmavbconsole.exe'
}
if (!(Test-Path -LiteralPath $EnigmaConsole -PathType Leaf)) {
    throw 'Install Enigma Virtual Box or set -PenigmaConsole to the full path to enigmavbconsole.exe.'
}
$EnigmaConsole = (Resolve-Path -LiteralPath $EnigmaConsole).Path

Add-Type -AssemblyName System.IO.Compression.FileSystem

function Copy-NativeLibrary($JarFilter, $Resource) {
    $jars = @(Get-ChildItem -LiteralPath $appDirectory -File | Where-Object Name -Like $JarFilter)
    if ($jars.Count -ne 1) {
        throw "Expected one $JarFilter in the app image, found $($jars.Count)."
    }

    $archive = [IO.Compression.ZipFile]::OpenRead($jars[0].FullName)
    try {
        $entry = $archive.GetEntry($Resource)
        if (!$entry) { throw "Missing $Resource in $($jars[0].Name)." }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $nativeDirectory $entry.Name))
    } finally {
        $archive.Dispose()
    }
}

function Write-VirtualDirectory($Name, $Path) {
    $writer.WriteStartElement('File')
    $writer.WriteElementString('Type', '3')
    $writer.WriteElementString('Name', $Name)
    $writer.WriteElementString('Action', '0')
    $writer.WriteStartElement('Files')
    foreach ($item in (Get-ChildItem -LiteralPath $Path -Force | Sort-Object Name)) {
        if ($item.PSIsContainer) {
            Write-VirtualDirectory $item.Name $item.FullName
        } elseif ($item.FullName -ne $launcher) {
            $writer.WriteStartElement('File')
            $writer.WriteElementString('Type', '2')
            $writer.WriteElementString('Name', $item.Name)
            $writer.WriteElementString('File', $item.FullName)
            $writer.WriteElementString('Action', '0')
            $writer.WriteEndElement()
        }
    }
    $writer.WriteEndElement()
    $writer.WriteEndElement()
}

$outputDirectory = Split-Path -Parent $OutputFile
$outputName = Split-Path -Leaf $OutputFile
$staging = Join-Path $outputDirectory ('enigma-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $staging | Out-Null
try {
    $image = Join-Path $staging 'image'
    Copy-Item -LiteralPath $AppImage -Destination $image -Recurse
    $launcher = Join-Path $image 'BotakTTSClient.exe'
    $appDirectory = Join-Path $image 'app'
    $nativeDirectory = Join-Path $appDirectory 'native'
    New-Item -ItemType Directory -Path $nativeDirectory | Out-Null
    Copy-NativeLibrary 'flatlaf-*.jar' 'com/formdev/flatlaf/natives/flatlaf-windows-x86_64.dll'
    Copy-NativeLibrary 'jna-[0-9]*.jar' 'com/sun/jna/win32-x86-64/jnidispatch.dll'
    Copy-NativeLibrary 'jnativehook-*.jar' 'org/jnativehook/lib/windows/x86_64/JNativeHook.dll'

    # jpackage looks for the configuration matching the name of the running EXE.
    $config = Join-Path $appDirectory ([IO.Path]::GetFileNameWithoutExtension($outputName) + '.cfg')
    $options = @(
        'java-options=-Djava.library.path=$APPDIR\native'
        'java-options=-Djna.boot.library.path=$APPDIR\native'
        'java-options=-Dflatlaf.nativeLibraryPath=system'
    )
    $originalConfig = [IO.File]::ReadAllText((Join-Path $appDirectory 'BotakTTSClient.cfg'))
    [IO.File]::WriteAllText($config, $originalConfig.TrimEnd() + "`r`n" + ($options -join "`r`n") + "`r`n")

    $packed = Join-Path $staging $outputName
    $projectFile = Join-Path $staging 'portable.evb'
    $xml = New-Object Text.StringBuilder
    $settings = New-Object Xml.XmlWriterSettings
    $settings.OmitXmlDeclaration = $true
    $settings.ConformanceLevel = [Xml.ConformanceLevel]::Fragment
    $writer = [Xml.XmlWriter]::Create($xml, $settings)
    try {
        $writer.WriteElementString('InputFile', $launcher)
        $writer.WriteElementString('OutputFile', $packed)
        $writer.WriteStartElement('Files')
        $writer.WriteElementString('Enabled', 'True')
        $writer.WriteElementString('CompressFiles', 'False')
        $writer.WriteStartElement('Files')
        Write-VirtualDirectory '%DEFAULT FOLDER%' $image
        $writer.WriteEndElement()
        $writer.WriteEndElement()
        $writer.WriteStartElement('Options')
        $writer.WriteElementString('MapExecutableWithTemporaryFile', 'False')
        $writer.WriteEndElement()
    } finally {
        $writer.Dispose()
    }
    # Enigma uses an unnamed outer tag in its project files.
    [IO.File]::WriteAllText($projectFile, '<?xml version="1.0" encoding="UTF-8"?>' + "`r`n<>" + $xml.ToString() + '</>')

    & $EnigmaConsole $projectFile
    if ($LASTEXITCODE -ne 0 -or !(Test-Path -LiteralPath $packed -PathType Leaf) -or
        (Get-Item -LiteralPath $packed).Length -le (Get-Item -LiteralPath $launcher).Length) {
        throw "Enigma packaging failed (exit code $LASTEXITCODE)."
    }
    Move-Item -LiteralPath $packed -Destination $OutputFile -Force
} finally {
    Remove-Item -LiteralPath $staging -Recurse -Force
}
