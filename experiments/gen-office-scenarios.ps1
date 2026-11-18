# experiments/gen-office-scenarios.ps1
# 추가 시나리오 실험(결과.md 8장)의 Office 문서 이력을 실제 Word / Excel / PowerPoint(COM)로 저장해 만든다.
# gen-scenarios.mjs가 만든 <데이터셋>/_plans/<계열>.json(처음 문서 + 버전마다 할 일)을 읽어
# <데이터셋>/<계열>/v01.<ext> … v20.<ext>와 meta.json을 쓴다. 문서는 열어 둔 채 고치고 버전마다 "다른 이름으로 저장"한다.
#
# 실행:  powershell -ExecutionPolicy Bypass -File experiments\gen-office-scenarios.ps1 -Dataset <데이터셋 폴더> [-Only docx-imgdel]
# 필요:  Windows + Microsoft Office, System.Drawing(홀수 번호 그림을 JPEG로 바꾼다)
param(
    [Parameter(Mandatory = $true)][string]$Dataset,
    [string]$Only = ''
)
$ErrorActionPreference = 'Stop'
$Dataset = (Resolve-Path $Dataset).Path
$planDir = Join-Path $Dataset '_plans'
$imageDir = [string](Join-Path $planDir '_images')

function New-SeriesDir($name) {
    $dir = Join-Path $Dataset $name
    # 폴더 자체가 아니라 안의 파일을 지운다(탐색기나 셸이 폴더를 열어 두면 폴더는 지워지지 않는다)
    New-Item -ItemType Directory -Force $dir | Out-Null
    Get-ChildItem $dir | Remove-Item -Recurse -Force
    return $dir
}
function Write-Meta($dir, $plan) {
    $meta = [ordered]@{ series = $plan.series; versions = $plan.versions; type = $plan.kind; ext = $plan.kind; ratio = $null; group = 'scenario'; how = $plan.how }
    $json = $meta | ConvertTo-Json
    [System.IO.File]::WriteAllText((Join-Path $dir 'meta.json'), $json, (New-Object System.Text.UTF8Encoding($false)))
}
function VName($v, $ext) { return ('v{0:d2}.{1}' -f $v, $ext) }
# COM 메서드에 넘기는 경로는 반드시 [string]으로 바꾼다(gen-office.ps1 참고)
function PathOf($dir, $name) { return [string][System.IO.Path]::Combine([string]$dir, [string]$name) }
function Assert-Equal($actual, $expected, $what) { if ($actual -ne $expected) { throw "$what : 기대 $expected, 실제 $actual" } }

# ───────── 그림: 홀수 번호는 PNG를 JPEG(품질 85)로 바꿔 둔다 ─────────
Add-Type -AssemblyName System.Drawing
$jpegCodec = [System.Drawing.Imaging.ImageCodecInfo]::GetImageEncoders() | Where-Object { $_.MimeType -eq 'image/jpeg' }
$jpegParams = New-Object System.Drawing.Imaging.EncoderParameters(1)
$jpegParams.Param[0] = New-Object System.Drawing.Imaging.EncoderParameter([System.Drawing.Imaging.Encoder]::Quality, [long]85)
Get-ChildItem $imageDir -Filter 'scn*.png' | ForEach-Object {
    $n = [int]($_.BaseName.Substring(3))
    if ($n % 2 -eq 1) {
        $img = [System.Drawing.Image]::FromFile($_.FullName)
        try { $img.Save((PathOf $imageDir ('scn{0:d2}.jpg' -f $n)), $jpegCodec, $jpegParams) } finally { $img.Dispose() }
    }
}

# ───────── Word ─────────
function Find-InlinePic($doc, $id) {
    foreach ($s in $doc.InlineShapes) { if ($s.AlternativeText -eq $id) { return $s } }
    throw "그림을 찾지 못함: $id"
}
function Add-InlinePic($doc, $range, $item) {
    $pic = $doc.InlineShapes.AddPicture((PathOf $imageDir $item.image), $false, $true, $range)
    $pic.AlternativeText = [string]$item.id
}
function Make-Docx($word, $plan, $dir) {
    $doc = $word.Documents.Add()
    # 처음 문서: 문단을 하나씩 끝에 붙인다(글 또는 그림 한 장짜리 문단)
    $first = $true
    foreach ($item in $plan.base.items) {
        if (-not $first) { $doc.Content.InsertParagraphAfter() }
        $first = $false
        $r = $doc.Paragraphs.Last.Range
        $r.Collapse(1) # wdCollapseStart: 빈 마지막 문단의 문단 기호 앞
        if ($item.t -eq 'p') { $r.InsertAfter([string]$item.text) }
        elseif ($item.t -eq 'img') { Add-InlinePic $doc $r $item }
    }
    $expected = @($plan.base.items).Count
    Assert-Equal $doc.Paragraphs.Count $expected "$($plan.series) 처음 문단 수"
    $checkParagraphs = $true
    if ($plan.base.table) {
        $checkParagraphs = $false # 표를 넣으면 칸마다 문단이 생긴다
        $tb = $plan.base.table
        $table = $doc.Tables.Add($doc.Paragraphs.Item([int]$tb.at).Range, [int]$tb.rows, [int]$tb.cols)
        $table.Borders.Enable = $true
        for ($row = 1; $row -le $tb.rows; $row++) {
            for ($col = 1; $col -le $tb.cols; $col++) { $table.Cell($row, $col).Range.Text = [string]$tb.cells[$row - 1][$col - 1] }
        }
    }
    foreach ($sp in @($plan.base.shapes)) {
        if (-not $sp) { continue }
        $shape = $doc.Shapes.AddShape([int]$sp.type, [single]$sp.left, [single]$sp.top, [single]$sp.width, [single]$sp.height, $doc.Paragraphs.Item(1).Range)
        $shape.Name = [string]$sp.name
        $shape.Fill.ForeColor.RGB = [int]$sp.color
        $shape.TextFrame.TextRange.Text = [string]$sp.text
    }
    for ($v = 1; $v -le $plan.versions; $v++) {
        if ($v -gt 1) {
            foreach ($op in $plan.ops[$v - 2]) {
                switch ($op.op) {
                    'addImage' {
                        $count = $doc.Paragraphs.Count
                        if ([int]$op.at -gt $count) {
                            $doc.Content.InsertParagraphAfter()
                            $r = $doc.Paragraphs.Last.Range
                        } else {
                            $doc.Paragraphs.Item([int]$op.at).Range.InsertParagraphBefore()
                            $r = $doc.Paragraphs.Item([int]$op.at).Range
                        }
                        $r.Collapse(1)
                        Add-InlinePic $doc $r $op
                        $expected++
                    }
                    'delImage' {
                        $pic = Find-InlinePic $doc $op.id
                        $pic.Range.Paragraphs.Item(1).Range.Delete() | Out-Null
                        $expected--
                    }
                    'swapImage' {
                        $pic = Find-InlinePic $doc $op.id
                        $r = $pic.Range
                        $pic.Delete()
                        $r.Collapse(1)
                        Add-InlinePic $doc $r ([pscustomobject]@{ id = $op.newId; image = $op.image })
                    }
                    'cell' { $doc.Tables.Item(1).Cell([int]$op.row, [int]$op.col).Range.Text = [string]$op.text }
                    'shape' {
                        $shape = $doc.Shapes.Item([string]$op.name)
                        $shape.Left = [single]$op.left; $shape.Top = [single]$op.top
                        $shape.Width = [single]$op.width; $shape.Height = [single]$op.height
                        $shape.Fill.ForeColor.RGB = [int]$op.color
                    }
                    default { throw "모르는 작업: $($op.op)" }
                }
            }
            if ($checkParagraphs) { Assert-Equal $doc.Paragraphs.Count $expected "$($plan.series) v$v 문단 수" }
        }
        $doc.SaveAs2((PathOf $dir (VName $v 'docx')), 16) # wdFormatDocumentDefault
    }
    $doc.Close(0)
}

# ───────── PowerPoint ─────────
function Make-Pptx($ppt, $plan, $dir) {
    $pres = $ppt.Presentations.Add(0) # 창 없이
    $s = 0
    foreach ($sl in $plan.base.slides) {
        $s++
        if ($sl.shapes) {
            $slide = $pres.Slides.Add($s, 12) # ppLayoutBlank
            $title = $slide.Shapes.AddTextbox(1, 30, 20, 660, 50)
            $title.TextFrame.TextRange.Text = [string]$sl.title
            foreach ($sp in $sl.shapes) {
                $shape = $slide.Shapes.AddShape([int]$sp.type, [single]$sp.left, [single]$sp.top, [single]$sp.width, [single]$sp.height)
                $shape.Name = [string]$sp.name
                $shape.Fill.ForeColor.RGB = [int]$sp.color
                $shape.TextFrame.TextRange.Text = [string]$sp.text
            }
        } else {
            $slide = $pres.Slides.Add($s, 2) # ppLayoutText
            $slide.Shapes.Item(1).TextFrame.TextRange.Text = [string]$sl.title
            $slide.Shapes.Item(2).TextFrame.TextRange.Text = (@($sl.body) -join "`r")
        }
    }
    foreach ($p in @($plan.base.pictures)) {
        if (-not $p) { continue }
        $pic = $pres.Slides.Item([int]$p.slide).Shapes.AddPicture((PathOf $imageDir $p.image), $false, $true, [single]$p.left, [single]$p.top, [single]$p.width, [single]$p.height)
        $pic.Name = [string]$p.id
    }
    for ($v = 1; $v -le $plan.versions; $v++) {
        if ($v -gt 1) {
            foreach ($op in $plan.ops[$v - 2]) {
                $slide = $pres.Slides.Item([int]$op.slide)
                switch ($op.op) {
                    'shape' {
                        $shape = $slide.Shapes.Item([string]$op.name)
                        $shape.Left = [single]$op.left; $shape.Top = [single]$op.top
                        $shape.Width = [single]$op.width; $shape.Height = [single]$op.height
                        $shape.Fill.ForeColor.RGB = [int]$op.color
                    }
                    'addImage' {
                        $pic = $slide.Shapes.AddPicture((PathOf $imageDir $op.image), $false, $true, [single]$op.left, [single]$op.top, [single]$op.width, [single]$op.height)
                        $pic.Name = [string]$op.id
                    }
                    'delImage' { $slide.Shapes.Item([string]$op.id).Delete() }
                    default { throw "모르는 작업: $($op.op)" }
                }
            }
        }
        $pres.SaveAs((PathOf $dir (VName $v 'pptx')), 24) # ppSaveAsOpenXMLPresentation
    }
    $pres.Close()
}

# ───────── Excel ─────────
# 값은 늘 [object[,]] 배열로 대입한다(gen-office.ps1의 주석: 문자열·배열을 번갈아 대입하면 PowerShell 5.1이 형식을 잘못 묶는다)
function Set-Grid($sheet, $row, $col, $header, $data) {
    $rows = @($data).Count + $(if ($header) { 1 } else { 0 })
    $cols = $(if ($header) { @($header).Count } else { @($data[0]).Count })
    $grid = [object[,]]::new($rows, $cols)
    $r0 = 0
    if ($header) { for ($c = 0; $c -lt $cols; $c++) { $grid[0, $c] = [string]$header[$c] }; $r0 = 1 }
    for ($r = 0; $r -lt @($data).Count; $r++) { for ($c = 0; $c -lt $cols; $c++) { $grid[($r + $r0), $c] = $data[$r][$c] } }
    $sheet.Cells.Item($row, $col).Resize($rows, $cols).Value2 = $grid
}
function Make-Xlsx($excel, $plan, $dir) {
    $book = $excel.Workbooks.Add()
    $missing = [System.Reflection.Missing]::Value
    if ($plan.base.data) {
        # 차트 시나리오: 시트 1장 + 차트 2개
        $sheet = $book.Worksheets.Item(1)
        $sheet.Name = 'data'
        Set-Grid $sheet 1 1 $plan.base.header $plan.base.data
        $top = 10
        foreach ($ch in $plan.base.charts) {
            $co = $sheet.ChartObjects().Add(420, $top, 480, 280)
            $co.Chart.SetSourceData($sheet.Range("A1:E$([int]$ch.rows + 1)"))
            $co.Chart.ChartType = [int]$ch.type
            $top += 300
        }
    } else {
        # 시트 시나리오: 처음 시트들을 만들고 남는 기본 시트는 지운다
        $default = @()
        foreach ($ws in $book.Worksheets) { $default += $ws.Name }
        foreach ($sh in $plan.base.sheets) {
            $ws = $book.Worksheets.Add($missing, $book.Worksheets.Item($book.Worksheets.Count))
            $ws.Name = [string]$sh.name
            Set-Grid $ws 1 1 $plan.base.header $sh.data
        }
        foreach ($n in $default) { $book.Worksheets.Item($n).Delete() }
        Assert-Equal $book.Worksheets.Count @($plan.base.sheets).Count "$($plan.series) 처음 시트 수"
    }
    $expectedSheets = $book.Worksheets.Count
    for ($v = 1; $v -le $plan.versions; $v++) {
        if ($v -gt 1) {
            foreach ($op in $plan.ops[$v - 2]) {
                switch ($op.op) {
                    'cells' {
                        $sheet = $book.Worksheets.Item('data')
                        foreach ($chg in $op.changes) { Set-Grid $sheet ([int]$chg[0] + 1) ([int]$chg[1]) $null @(, @($chg[2])) }
                    }
                    'addSheet' {
                        $ws = $book.Worksheets.Add($missing, $book.Worksheets.Item($book.Worksheets.Count))
                        $ws.Name = [string]$op.name
                        Set-Grid $ws 1 1 $plan.base.header $op.data
                        $expectedSheets++
                    }
                    'delSheet' { $book.Worksheets.Item([string]$op.name).Delete(); $expectedSheets-- }
                    default { throw "모르는 작업: $($op.op)" }
                }
            }
            Assert-Equal $book.Worksheets.Count $expectedSheets "$($plan.series) v$v 시트 수"
        }
        $book.SaveAs((PathOf $dir (VName $v 'xlsx')), 51) # xlOpenXMLWorkbook
    }
    $book.Close($false)
}

# ───────── 실행 ─────────
$plans = @(Get-ChildItem $planDir -Filter '*.json' | Sort-Object Name | ForEach-Object {
    Get-Content -Raw -Encoding UTF8 $_.FullName | ConvertFrom-Json
})
if ($Only) { $plans = @($plans | Where-Object { $_.series -eq $Only }) }

$apps = @{}
try {
    foreach ($plan in $plans) {
        $started = Get-Date
        $dir = New-SeriesDir $plan.series
        switch ($plan.kind) {
            'docx' {
                if (-not $apps.word) { $apps.word = New-Object -ComObject Word.Application; $apps.word.Visible = $false; $apps.word.DisplayAlerts = 0 }
                Make-Docx $apps.word $plan $dir
            }
            'xlsx' {
                if (-not $apps.excel) { $apps.excel = New-Object -ComObject Excel.Application; $apps.excel.Visible = $false; $apps.excel.DisplayAlerts = $false }
                Make-Xlsx $apps.excel $plan $dir
            }
            'pptx' {
                if (-not $apps.ppt) { $apps.ppt = New-Object -ComObject PowerPoint.Application }
                Make-Pptx $apps.ppt $plan $dir
            }
        }
        Write-Meta $dir $plan
        Write-Host ("{0}: {1}개 버전 ({2:n0}초)" -f $plan.series, $plan.versions, ((Get-Date) - $started).TotalSeconds)
    }
}
finally {
    if ($apps.word) { $apps.word.Quit() }
    if ($apps.excel) { $apps.excel.Quit() }
    if ($apps.ppt) { $apps.ppt.Quit() }
}
