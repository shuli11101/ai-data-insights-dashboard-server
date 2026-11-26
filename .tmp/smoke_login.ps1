$ErrorActionPreference = 'Stop'

$base = 'http://127.0.0.1:8081/api'
$redisExe = 'redis-cli.exe'
$redisCommon = @('-h', '127.0.0.1', '-p', '6379', '-a', 'abc771103', '-n', '1', '--no-auth-warning')

function CallApi([string]$method, [string]$path, [string]$json) {
    try {
        $resp = Invoke-WebRequest -Uri ($base + $path) -Method $method `
            -ContentType 'application/json; charset=utf-8' `
            -Body ([Text.Encoding]::UTF8.GetBytes($json)) -UseBasicParsing
        return [pscustomobject]@{ Status = [int]$resp.StatusCode; Body = $resp.Content }
    } catch {
        $r = $_.Exception.Response
        if ($null -eq $r) {
            return [pscustomobject]@{ Status = 0; Body = $_.Exception.Message }
        }
        $reader = New-Object System.IO.StreamReader($r.GetResponseStream(), [Text.Encoding]::UTF8)
        $body = $reader.ReadToEnd()
        $reader.Close()
        return [pscustomobject]@{ Status = [int]$r.StatusCode; Body = $body }
    }
}

function GetVerifyCode([string]$phone) {
    return (& $redisExe @redisCommon GET ('auth:verify-code:' + $phone)).Trim()
}

function JsonPhone([string]$phone) {
    return '{{"phone":"{0}"}}' -f $phone
}

function JsonPhoneCode([string]$phone, [string]$code) {
    return '{{"phone":"{0}","code":"{1}"}}' -f $phone, $code
}

function JsonPhonePwd([string]$phone, [string]$pwd) {
    return '{{"phone":"{0}","password":"{1}"}}' -f $phone, $pwd
}

$newPhone = '139' + (Get-Random -Minimum 10000000 -Maximum 99999999)
$regPhone = '138' + (Get-Random -Minimum 10000000 -Maximum 99999999)
Write-Output "== test phones new=$newPhone reg=$regPhone"

Write-Output '--- A. code login for unregistered phone (auto register)'
$r = CallApi 'POST' '/auth/sms-code' (JsonPhone $newPhone)
Write-Output ('A1 send code: ' + $r.Status + ' ' + $r.Body)

$code = GetVerifyCode $newPhone
Write-Output ('A2 redis code: ' + $code)

$r = CallApi 'POST' '/auth/login' (JsonPhoneCode $newPhone $code)
Write-Output ('A3 code login (unregistered): ' + $r.Status + ' ' + $r.Body)

$r = CallApi 'POST' '/auth/login' (JsonPhoneCode $newPhone $code)
Write-Output ('A4 reuse same code: ' + $r.Status + ' ' + $r.Body)

$r = CallApi 'POST' '/auth/login' (JsonPhonePwd $newPhone 'abc12345')
Write-Output ('A5 password login on auto-registered account: ' + $r.Status + ' ' + $r.Body)

Write-Output '--- B. registered account, both channels'
$r = CallApi 'POST' '/auth/sms-code' (JsonPhone $regPhone)
Write-Output ('B1 send code: ' + $r.Status)

$code2 = GetVerifyCode $regPhone
$regBody = '{{"phone":"{0}","code":"{1}","password":"abc12345"}}' -f $regPhone, $code2
$r = CallApi 'POST' '/auth/register' $regBody
Write-Output ('B2 register: ' + $r.Status + ' ' + $r.Body)

$r = CallApi 'POST' '/auth/login' (JsonPhonePwd $regPhone 'abc12345')
Write-Output ('B3 password login after register: ' + $r.Status + ' ' + $r.Body)

& $redisExe @redisCommon DEL ('auth:verify-code-resend:' + $regPhone) | Out-Null
$r = CallApi 'POST' '/auth/sms-code' (JsonPhone $regPhone)
$code3 = GetVerifyCode $regPhone
$r = CallApi 'POST' '/auth/login' (JsonPhoneCode $regPhone $code3)
Write-Output ('B4 code login on registered phone: ' + $r.Status + ' ' + $r.Body)

Write-Output '--- C. password failure lock'
& $redisExe @redisCommon DEL ('auth:login-fail:' + $regPhone) | Out-Null
foreach ($i in 1..5) {
    $r = CallApi 'POST' '/auth/login' (JsonPhonePwd $regPhone 'wrong1234')
    Write-Output ('C' + $i + ' wrong password: ' + $r.Status)
}
$r = CallApi 'POST' '/auth/login' (JsonPhonePwd $regPhone 'abc12345')
Write-Output ('C6 correct password while locked: ' + $r.Status + ' ' + $r.Body)

Write-Output '--- D. code login unlocks and resets counter'
& $redisExe @redisCommon DEL ('auth:verify-code-resend:' + $regPhone) | Out-Null
$r = CallApi 'POST' '/auth/sms-code' (JsonPhone $regPhone)
$code4 = GetVerifyCode $regPhone
$r = CallApi 'POST' '/auth/login' (JsonPhoneCode $regPhone $code4)
Write-Output ('D1 code login after lock: ' + $r.Status + ' ' + $r.Body)

$r = CallApi 'POST' '/auth/login' (JsonPhonePwd $regPhone 'abc12345')
Write-Output ('D2 password login after counter reset: ' + $r.Status)

$r = CallApi 'POST' '/auth/login' (JsonPhone $regPhone)
Write-Output ('D3 empty password and code: ' + $r.Status + ' ' + $r.Body)

Write-Output '--- E. validation boundary'
$r = CallApi 'POST' '/auth/login' (JsonPhoneCode $regPhone '12ab')
Write-Output ('E1 invalid code format: ' + $r.Status + ' ' + $r.Body)

Write-Output '== done'