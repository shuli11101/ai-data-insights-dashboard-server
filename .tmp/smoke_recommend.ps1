$ErrorActionPreference = 'Stop'
$base = 'http://127.0.0.1:8081/api'

$loginBody = '{"phone":"15818766283","code":"893023"}'
try {
    $login = Invoke-RestMethod ($base + '/auth/login') -Method Post -ContentType 'application/json' -Body $loginBody -TimeoutSec 20
} catch {
    $resp = $_.Exception.Response
    if ($resp) {
        $sr = New-Object System.IO.StreamReader($resp.GetResponseStream())
        'LOGIN FAILED: ' + [int]$resp.StatusCode + ' ' + $sr.ReadToEnd()
        $sr.Close()
    } else {
        'LOGIN FAILED: ' + $_.Exception.Message
    }
    return
}

$headers = @{ Authorization = ('Bearer ' + $login.data.token) }
'login ok, token_len=' + $login.data.token.Length

function Get-List($query) {
    return Invoke-RestMethod ($base + '/home/jobList' + $query) -Headers $headers -TimeoutSec 30
}

function ShowList($r) {
    foreach ($j in $r.data.list) {
        $tags = @($j.skill_tags | ForEach-Object { $_.ToString().ToLower() })
        $hit = ($tags -contains 'vue') -or ($tags -contains 'react')
        $head = (@($j.skill_tags | Select-Object -First 4) -join '/')
        '  id=' + $j.id + ' hit=' + $hit + ' skills=' + $head
    }
}

$r1 = Get-List '?page=1&size=5'
'== intention (Vue/React) page1 =='
'seed=' + $r1.data.seed + ' total=' + $r1.data.total
ShowList $r1

$seed = $r1.data.seed
$p1 = Get-List ('?page=1&size=5&seed=' + $seed)
$p2 = Get-List ('?page=2&size=5&seed=' + $seed)
$ids1 = @($p1.data.list | ForEach-Object { $_.id })
$ids2 = @($p2.data.list | ForEach-Object { $_.id })
$overlap = @($ids1 | Where-Object { $ids2 -contains $_ })
'same-seed p1=' + ($ids1 -join ',')
'same-seed p2=' + ($ids2 -join ',')
'overlap_count=' + $overlap.Count
'stable_with_seed=' + (($ids1 -join ',') -eq ((@($r1.data.list | ForEach-Object { $_.id })) -join ','))

$r2 = Get-List '?page=1&size=5'
$ids2a = @($r2.data.list | ForEach-Object { $_.id })
'new-seed=' + $r2.data.seed
'new-seed ids=' + ($ids2a -join ',')
'same_as_first=' + (($ids2a -join ',') -eq ($ids1 -join ','))