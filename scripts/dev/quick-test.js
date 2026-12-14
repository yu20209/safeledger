const HDR = { 'Content-Type': 'application/json', 'X-Requested-With': 'SafeLedger' };
const SVC = 'http://localhost:8080';

async function main() {
  // Manual cookie jar
  let cookies = '';
  
  async function doFetch(url, opts) {
    const headers = { ...(opts.headers || {}) };
    if (cookies) headers['Cookie'] = cookies;
    const res = await fetch(url, { ...opts, headers });
    // Capture Set-Cookie
    const sc = res.headers.getSetCookie ? res.headers.getSetCookie() : [];
    if (res.headers.get('set-cookie')) {
      cookies = res.headers.get('set-cookie').split(';')[0];
    }
    return res;
  }

  // Step 1: create session
  const sres = await doFetch(SVC + '/api/session', {
    method: 'POST', headers: HDR,
    body: JSON.stringify({ customerId: '11111111-1111-4111-8111-000000000001' })
  });
  const sessData = await sres.json();
  console.log('Session:', JSON.stringify(sessData), 'cookies:', cookies.substring(0,30));

  // Step 2: chat
  const cres = await doFetch(SVC + '/api/chat', {
    method: 'POST', headers: HDR,
    body: JSON.stringify({ message: '转 3000 给第一个收款人，从储蓄账户' })
  });
  const chatText = await cres.text();
  console.log('\n=== RESULT (HTTP ' + cres.status + ') ===');
  console.log('BODY:', chatText.substring(0, 2000));
}
main().catch(e => console.error(e));
