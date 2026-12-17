param(
  [Parameter(Mandatory = $true)]
  [string]$Flag
)

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

if (-not (Test-Path -LiteralPath $Flag)) {
  return
}

$script:dots = 0
$script:ended = $false

$form = New-Object System.Windows.Forms.Form
$form.Text = '手机同屏'
$form.FormBorderStyle = [System.Windows.Forms.FormBorderStyle]::None
$form.StartPosition = [System.Windows.Forms.FormStartPosition]::CenterScreen
$form.Size = New-Object System.Drawing.Size(480, 240)
$form.BackColor = [System.Drawing.Color]::FromArgb(12, 71, 161)
$form.ForeColor = [System.Drawing.Color]::White
$form.Font = New-Object System.Drawing.Font('Microsoft YaHei UI', 10, [System.Drawing.FontStyle]::Regular, [System.Drawing.GraphicsUnit]::Pixel)
$form.ShowInTaskbar = $true

$accent = New-Object System.Windows.Forms.Panel
$accent.Location = New-Object System.Drawing.Point(0, 0)
$accent.Size = New-Object System.Drawing.Size(480, 6)
$accent.BackColor = [System.Drawing.Color]::FromArgb(90, 178, 255)
$form.Controls.Add($accent)

$title = New-Object System.Windows.Forms.Label
$title.Location = New-Object System.Drawing.Point(30, 32)
$title.Size = New-Object System.Drawing.Size(420, 42)
$title.Text = '手机同屏'
$title.Font = New-Object System.Drawing.Font('Microsoft YaHei UI', 24, [System.Drawing.FontStyle]::Bold, [System.Drawing.GraphicsUnit]::Pixel)
$title.BackColor = [System.Drawing.Color]::Transparent
$form.Controls.Add($title)

$subtitle = New-Object System.Windows.Forms.Label
$subtitle.Location = New-Object System.Drawing.Point(31, 80)
$subtitle.Size = New-Object System.Drawing.Size(420, 26)
$subtitle.Text = '首次启动，正在解压运行环境…'
$subtitle.Font = New-Object System.Drawing.Font('Microsoft YaHei UI', 11, [System.Drawing.FontStyle]::Regular, [System.Drawing.GraphicsUnit]::Pixel)
$subtitle.BackColor = [System.Drawing.Color]::Transparent
$form.Controls.Add($subtitle)

$bar = New-Object System.Windows.Forms.ProgressBar
$bar.Location = New-Object System.Drawing.Point(30, 130)
$bar.Size = New-Object System.Drawing.Size(420, 14)
$bar.Style = [System.Windows.Forms.ProgressBarStyle]::Marquee
$bar.MarqueeAnimationSpeed = 24
$form.Controls.Add($bar)

$status = New-Object System.Windows.Forms.Label
$status.Location = New-Object System.Drawing.Point(31, 164)
$status.Size = New-Object System.Drawing.Size(420, 24)
$status.Text = '正在准备组件'
$status.BackColor = [System.Drawing.Color]::Transparent
$form.Controls.Add($status)

$tip = New-Object System.Windows.Forms.Label
$tip.Location = New-Object System.Drawing.Point(31, 198)
$tip.Size = New-Object System.Drawing.Size(420, 22)
$tip.Text = '解压完成后自动进入，以后启动将直接使用缓存'
$tip.ForeColor = [System.Drawing.Color]::FromArgb(190, 220, 255)
$tip.BackColor = [System.Drawing.Color]::Transparent
$form.Controls.Add($tip)

$timer = New-Object System.Windows.Forms.Timer
$timer.Interval = 110
$timer.add_Tick({
    if (-not (Test-Path -LiteralPath $Flag)) {
      $script:ended = $true
      $form.Close()
      return
    }

    $script:dots = ($script:dots + 1) % 4
    $status.Text = '正在准备组件' + ('.' * $script:dots)
  })

$form.add_Shown({
    $form.Activate()
    $timer.Start()
  })

$form.add_FormClosed({
    $timer.Stop()
  })

[System.Windows.Forms.Application]::Run($form)
