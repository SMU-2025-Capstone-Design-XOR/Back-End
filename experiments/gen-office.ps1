# experiments/gen-office.ps1
# 실험용 Office 문서 이력을 실제 Word / Excel / PowerPoint(COM)로 저장해 만든다.
# gen-dataset.mjs가 만든 <데이터셋>/_office/<계열>/vNN.json(문단·행·글머리 내용)을 읽어
# <데이터셋>/<계열>/v01.docx … v20.docx (xlsx, pptx)와 meta.json을 쓴다.
# plan.json에 pdf=true인 docx 계열은 같은 버전을 PDF로도 내보낸다(<데이터셋>/pdf-rNN/).
#
# 실행:  powershell -ExecutionPolicy Bypass -File experiments\gen-office.ps1 -Dataset <데이터셋 폴더> [-Only docx-r01]
# 필요:  Windows + Microsoft Office. 문서는 열어 둔 채 내용을 고치고 "다른 이름으로 저장"한다(저장마다 패키지 전체를 Office가 다시 쓴다).
param(
    [Parameter(Mandatory = $true)][string]$Dataset,
    [string]$Only = ''
)
$ErrorActionPreference = 'Stop'
$Dataset = (Resolve-Path $Dataset).Path
$officeDir = Join-Path $Dataset '_office'
$imageDir = Join-Path $officeDir '_images'

function Read-Json($path) {
    # PowerShell 5.1의 ConvertFrom-Json은 배열을 한 덩어리로 내보낸다. 변수에 받아 풀리지 않게 그대로 돌려준다
    $data = Get-Content -Raw -Encoding UTF8 $path | ConvertFrom-Json
    return , $data
}
function New-SeriesDir($name) {
    $dir = Join-Path $Dataset $name
    if (Test-Path $dir) { Remove-Item -Recurse -Force $dir }
    New-Item -ItemType Directory -Force $dir | Out-Null
    return $dir
}
function Write-Meta($dir, $name, $type, $ext, $ratio, $versions, $how) {
    $meta = [ordered]@{ series = $name; versions = $versions; type = $type; ext = $ext; ratio = $ratio; group = 'office'; how = $how }
    $json = $meta | ConvertTo-Json
    [System.IO.File]::WriteAllText((Join-Path $dir 'meta.json'), $json, (New-Object System.Text.UTF8Encoding($false)))
}
function VName($v, $ext) { return ('v{0:d2}.{1}' -f $v, $ext) }
# COM 메서드에 넘기는 경로는 반드시 [string]으로 바꾼다. Join-Path 결과(PSObject로 감싼 문자열)를 그대로 넘기면 Word의 SaveAs2가 끝나지 않는다
function PathOf($dir, $name) { return [string][System.IO.Path]::Combine([string]$dir, [string]$name) }

# ───────── Word ─────────
function Make-Docx($word, $plan, $planDir) {
    $name = $plan.series
    $dir = New-SeriesDir $name
    $pdfDir = $null
    if ($plan.pdf) { $pdfDir = New-SeriesDir ('pdf-r{0:d2}' -f $plan.ratio) }
    $doc = $word.Documents.Add()
    $prev = Read-Json (Join-Path $planDir (VName 1 'json'))
    if ($plan.english) { $doc.Content.Font.Name = 'Georgia' }
    $doc.Content.InsertAfter(($prev -join "`r"))
    if ($plan.english) { $doc.Content.Font.Name = 'Georgia' }
    if ($plan.images) {
        # 그림은 문서 끝에 넣는다(본문 문단 번호가 밀리지 않게)
        for ($i = 1; $i -le $plan.images; $i++) {
            $doc.Content.InsertParagraphAfter()
            $range = $doc.Content
            $range.Collapse(0) # wdCollapseEnd
            $doc.InlineShapes.AddPicture((PathOf $imageDir ('img{0:d2}.png' -f $i)), $false, $true, $range) | Out-Null
        }
    }
    if ($plan.embedFonts) {
        $doc.EmbedTrueTypeFonts = $true
        $doc.SaveSubsetFonts = ($plan.embedFonts -eq 'subset')
    }
    for ($v = 1; $v -le $plan.versions; $v++) {
        if ($v -gt 1) {
            $next = Read-Json (Join-Path $planDir (VName $v 'json'))
            for ($i = 0; $i -lt $next.Count; $i++) {
                if ($next[$i] -cne $prev[$i]) {
                    $range = $doc.Paragraphs.Item($i + 1).Range
                    $range.MoveEnd(1, -1) | Out-Null # 문단 기호는 남긴다
                    $range.Text = $next[$i]
                }
            }
            $prev = $next
        }
        $doc.SaveAs2((PathOf $dir (VName $v 'docx')), 16) # wdFormatDocumentDefault
        if ($pdfDir) { $doc.ExportAsFixedFormat((PathOf $pdfDir (VName $v 'pdf')), 17) } # wdExportFormatPDF
    }
    $doc.Close(0)
    $how = "Word(COM)로 저장. 문단 150개, 버전마다 문단의 $($plan.ratio)%에서 낱말 일부를 바꿈"
    if ($plan.images) { $how += ", 그림 $($plan.images)장 포함(그림은 고치지 않음)" }
    if ($plan.embedFonts -eq 'full') { $how += ', 글꼴 포함(전체), 영문 Georgia' }
    if ($plan.embedFonts -eq 'subset') { $how += ', 글꼴 포함(쓰인 글자만), 영문 Georgia' }
    Write-Meta $dir $name 'docx' 'docx' $plan.ratio $plan.versions $how
    if ($pdfDir) {
        Write-Meta $pdfDir ('pdf-r{0:d2}' -f $plan.ratio) 'pdf' 'pdf' $plan.ratio $plan.versions "$name 의 각 버전을 Word(COM)에서 PDF로 내보냄"
    }
}

# ───────── Excel ─────────
function Make-Xlsx($excel, $plan, $planDir) {
    $name = $plan.series
    $dir = New-SeriesDir $name
    $book = $excel.Workbooks.Add()
    $sheet = $book.Worksheets.Item(1)
    $header = 'id', 'name', 'dept', 'date', 'amount', 'score', 'memo'
    for ($v = 1; $v -le $plan.versions; $v++) {
        $rows = Get-Content -Raw -Encoding UTF8 (Join-Path $planDir (VName $v 'json')) | ConvertFrom-Json
        $cols = $header.Count
        # 머리글도 같은 2차원 배열에 넣어 한 번에 대입한다. 같은 스크립트에서 Value2에 문자열과 배열을 번갈아 대입하면
        # PowerShell 5.1이 앞선 대입의 형식(문자열)으로 묶어 버려 배열 대입이 InvalidCastException으로 실패한다.
        # 배열은 [object[,]]::new 로 만든다(New-Object로 만들면 PSObject로 감싸진다).
        $grid = [object[,]]::new($rows.Count + 1, $cols)
        for ($c = 0; $c -lt $cols; $c++) { $grid[0, $c] = $header[$c] }
        for ($r = 0; $r -lt $rows.Count; $r++) { for ($c = 0; $c -lt $cols; $c++) { $grid[($r + 1), $c] = $rows[$r][$c] } }
        $target = $sheet.Range('A1').Resize($rows.Count + 1, $cols)
        $target.Value2 = $grid
        $file = [string](PathOf $dir (VName $v 'xlsx'))
        $book.SaveAs($file, 51) # xlOpenXMLWorkbook
    }
    $book.Close($false)
    Write-Meta $dir $name 'xlsx' 'xlsx' $plan.ratio $plan.versions "Excel(COM)로 저장. 2000행×7열, 버전마다 행의 $($plan.ratio)%에서 칸 일부를 바꿈"
}

# ───────── PowerPoint ─────────
function Make-Pptx($ppt, $plan, $planDir) {
    $name = $plan.series
    $dir = New-SeriesDir $name
    $pres = $ppt.Presentations.Add(0) # 창 없이
    $perSlide = 5
    $prev = Read-Json (Join-Path $planDir (VName 1 'json'))
    $slideCount = [int]($prev.Count / $perSlide)
    for ($s = 1; $s -le $slideCount; $s++) {
        $slide = $pres.Slides.Add($s, 2) # ppLayoutText
        $slide.Shapes.Item(1).TextFrame.TextRange.Text = "Slide $s"
        $slide.Shapes.Item(2).TextFrame.TextRange.Text = ($prev[(($s - 1) * $perSlide)..($s * $perSlide - 1)] -join "`r")
        if ($plan.images -and $s -le $plan.images) {
            $slide.Shapes.AddPicture((PathOf $imageDir ('img{0:d2}.png' -f $s)), $false, $true, 400, 300, 240, 180) | Out-Null
        }
    }
    for ($v = 1; $v -le $plan.versions; $v++) {
        if ($v -gt 1) {
            $next = Read-Json (Join-Path $planDir (VName $v 'json'))
            for ($s = 1; $s -le $slideCount; $s++) {
                $from = ($s - 1) * $perSlide
                $changed = $false
                for ($i = $from; $i -lt $from + $perSlide; $i++) { if ($next[$i] -cne $prev[$i]) { $changed = $true } }
                if ($changed) {
                    $pres.Slides.Item($s).Shapes.Item(2).TextFrame.TextRange.Text = ($next[$from..($from + $perSlide - 1)] -join "`r")
                }
            }
            $prev = $next
        }
        $pres.SaveAs((PathOf $dir (VName $v 'pptx')), 24) # ppSaveAsOpenXMLPresentation
    }
    $pres.Close()
    $how = "PowerPoint(COM)로 저장. 슬라이드 $slideCount 장×글머리 5줄, 버전마다 글머리의 $($plan.ratio)%에서 낱말 일부를 바꿈"
    if ($plan.images) { $how += ", 그림 $($plan.images)장 포함(그림은 고치지 않음)" }
    Write-Meta $dir $name 'pptx' 'pptx' $plan.ratio $plan.versions $how
}

# ───────── 실행 ─────────
$plans = Get-ChildItem -Directory $officeDir | Where-Object { Test-Path (Join-Path $_.FullName 'plan.json') } | ForEach-Object {
    $p = Get-Content -Raw -Encoding UTF8 (Join-Path $_.FullName 'plan.json') | ConvertFrom-Json
    $p | Add-Member -NotePropertyName dir -NotePropertyValue $_.FullName -PassThru
}
if ($Only) { $plans = @($plans | Where-Object { $_.series -eq $Only }) }

$apps = @{}
try {
    foreach ($plan in $plans) {
        $started = Get-Date
        switch ($plan.kind) {
            'docx' {
                if (-not $apps.word) { $apps.word = New-Object -ComObject Word.Application; $apps.word.Visible = $false; $apps.word.DisplayAlerts = 0 }
                Make-Docx $apps.word $plan $plan.dir
            }
            'xlsx' {
                if (-not $apps.excel) { $apps.excel = New-Object -ComObject Excel.Application; $apps.excel.Visible = $false; $apps.excel.DisplayAlerts = $false }
                Make-Xlsx $apps.excel $plan $plan.dir
            }
            'pptx' {
                if (-not $apps.ppt) { $apps.ppt = New-Object -ComObject PowerPoint.Application }
                Make-Pptx $apps.ppt $plan $plan.dir
            }
        }
        Write-Host ("{0}: {1}개 버전 ({2:n0}초)" -f $plan.series, $plan.versions, ((Get-Date) - $started).TotalSeconds)
    }
}
finally {
    if ($apps.word) { $apps.word.Quit() }
    if ($apps.excel) { $apps.excel.Quit() }
    if ($apps.ppt) { $apps.ppt.Quit() }
}
