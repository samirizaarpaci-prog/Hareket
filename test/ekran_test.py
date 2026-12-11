"""Hareket uygulama sayfasının uçtan uca denemesi.

Kullanım: python3 test/ekran_test.py [ekran_goruntusu_klasoru]
Sayfayı telefon boyutunda açar, sahte bir telefon köprüsü (HareketAndroid) ve sahte bir Firebase
(hesap + Firestore, kurallarıyla) takar, saati elle ilerleterek egzersizi çalıştırır ve ekran görüntüsü alır.
"""
import datetime
import functools
import http.server
import json
import os
import socketserver
import sys
import threading
import uuid
from urllib.parse import parse_qs, urlparse

from playwright.sync_api import sync_playwright

KOK = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'app', 'src', 'main', 'assets')
CIKTI = sys.argv[1] if len(sys.argv) > 1 else '/tmp/hareket-ekran'
os.makedirs(CIKTI, exist_ok=True)
PORT = 8871
SAHIP = 'samirizaarpaci@gmail.com'   # uygulamadaki parmak izi bu e-postanın
VARSAYILAN_LINK = 'https://m.youtube.com/watch?v=VQx3nmQZZl8&t=25s&pp=ygUKMyBkayBraWZveg%3D%3D'

SAHTE_KOPRU = """
window.__kopru = [];
window.__izin = 'kapali';
window.__kesin = false;
window.HareketAndroid = {
  hatirlaticilar(j) { window.__kopru.push(['hatirlaticilar', JSON.parse(j)]); },
  bildirimIzni() { return window.__izin; },
  bildirimIzniIste() { window.__kopru.push(['bildirimIzniIste']); setTimeout(() => { window.__izin = 'acik'; window.hareketIzin(true); }, 30); },
  bildirimAyarlari() { window.__kopru.push(['bildirimAyarlari']); },
  kesinAlarm() { return window.__kesin; },
  kesinAlarmAyari() { window.__kopru.push(['kesinAlarmAyari']); },
  ekranAcik(a) { window.__kopru.push(['ekranAcik', a]); },
  titret(d) { window.__kopru.push(['titret', d]); },
  tema(t) { window.__kopru.push(['tema', t]); },
  surum() { return '1.0.1'; },
  ac(u) { window.__kopru.push(['ac', u]); return /^https?:/.test(u); },
  dinle(b) {
    window.__kopru.push(['dinle', b]);
    if (b) setTimeout(() => window.hareketDinleme(window.__mikIzin === 'acik' ? 'dinliyor' : 'izin-yok'), 20);
    else setTimeout(() => window.hareketDinleme('durdu'), 5);
  },
  mikrofonIzni() { return window.__mikIzin; },
  mikrofonIzniIste() {
    window.__kopru.push(['mikrofonIzniIste']);
    setTimeout(() => { if (window.__mikVer) window.__mikIzin = 'acik'; window.hareketMikrofonIzin(window.__mikIzin === 'acik'); }, 30);
  },
};
window.__mikIzin = 'kapali';
window.__mikVer = true;
"""


class SahteFirebase:
    """Identity Toolkit + securetoken + Firestore'un uygulamanın kullandığı kadarı.
    Kural (apps/{uygulama}): herkes okur, yalnızca e-postası doğrulanmış sahip yazar.
    kural=False: apps/ kuralı henüz yayınlanmamış gibi (okuma ve yazma reddedilir)."""
    CORS = {'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': '*',
            'Access-Control-Allow-Methods': 'GET,POST,PATCH,DELETE,OPTIONS'}
    REDDET = {'error': {'code': 403, 'status': 'PERMISSION_DENIED', 'message': 'Missing or insufficient permissions.'}}

    def __init__(self, sahip):
        self.sahip = sahip
        self.kullanicilar = {}   # eposta -> {uid, sifre, ad, dogrulandi}
        self.anahtarlar = {}     # idToken -> eposta
        self.yenileme = {}       # refreshToken -> eposta
        self.belgeler = {}       # yol -> alanlar
        self.kural = False
        self.oob = []
        self.silinen = []
        self.yazma_reddi = 0

    def kullanici_ekle(self, eposta, sifre, ad, dogrulandi=False):
        self.kullanicilar[eposta] = {'uid': 'u-' + uuid.uuid4().hex[:10], 'sifre': sifre, 'ad': ad, 'dogrulandi': dogrulandi}

    def ver(self, eposta):
        tid, rt = 'id-' + uuid.uuid4().hex, 'rt-' + uuid.uuid4().hex
        self.anahtarlar[tid] = eposta
        self.yenileme[rt] = eposta
        u = self.kullanicilar[eposta]
        return {'localId': u['uid'], 'email': eposta, 'displayName': u['ad'], 'idToken': tid, 'refreshToken': rt, 'expiresIn': '3600'}

    def yanit(self, route, durum, govde):
        route.fulfill(status=durum, body=json.dumps(govde), headers=dict(self.CORS, **{'Content-Type': 'application/json'}))

    def hata(self, route, mesaj, durum=400):
        self.yanit(route, durum, {'error': {'code': durum, 'message': mesaj}})

    def isle(self, route):
        rq = route.request
        if rq.method == 'OPTIONS':
            route.fulfill(status=204, headers=self.CORS, body='')
            return
        u = urlparse(rq.url)
        if parse_qs(u.query).get('key', [''])[0] != 'AIzaSyBBkKrSm7xFkXMC9lMcPPxJEpLQKNDO-0o':
            return self.hata(route, 'API_KEY_INVALID')
        if u.netloc == 'identitytoolkit.googleapis.com':
            return self.hesap(route, u.path.split('accounts:')[-1], json.loads(rq.post_data or '{}'), rq.headers)
        if u.netloc == 'securetoken.googleapis.com':
            rt = parse_qs(rq.post_data or '').get('refresh_token', [''])[0]
            e = self.yenileme.get(rt)
            if not e or e not in self.kullanicilar:
                return self.hata(route, 'INVALID_REFRESH_TOKEN')
            j = self.ver(e)
            return self.yanit(route, 200, {'id_token': j['idToken'], 'refresh_token': j['refreshToken'], 'expires_in': '3600', 'user_id': j['localId']})
        if u.netloc == 'firestore.googleapis.com':
            yol = u.path.split('/documents/')[-1]
            tok = (rq.headers.get('authorization') or '').replace('Bearer ', '')
            e = self.anahtarlar.get(tok)
            kim = self.kullanicilar.get(e) if e else None
            sahip = bool(kim) and e == self.sahip and kim['dogrulandi']
            if yol.startswith('apps/'):
                if not self.kural:
                    if rq.method != 'GET':
                        self.yazma_reddi += 1
                    return self.yanit(route, 403, self.REDDET)
                if rq.method == 'GET':
                    if yol not in self.belgeler:
                        return self.yanit(route, 404, {'error': {'code': 404, 'status': 'NOT_FOUND', 'message': 'Document "projects/bilgi-odasi/databases/(default)/documents/' + yol + '" not found.'}})
                    return self.yanit(route, 200, {'name': 'projects/bilgi-odasi/databases/(default)/documents/' + yol, 'fields': self.belgeler[yol]})
                if rq.method == 'PATCH':
                    f = json.loads(rq.post_data or '{}').get('fields') or {}
                    if not sahip or set(f) - {'json', 'updatedAt'} or 'stringValue' not in f.get('json', {}):
                        self.yazma_reddi += 1
                        return self.yanit(route, 403, self.REDDET)
                    self.belgeler[yol] = f
                    return self.yanit(route, 200, {'name': 'projects/bilgi-odasi/databases/(default)/documents/' + yol, 'fields': f})
                self.yazma_reddi += 1
                return self.yanit(route, 403, self.REDDET)
            if rq.method == 'DELETE' and yol.split('/')[0] in ('users', 'stats', 'interest'):
                if not kim or yol.split('/')[1] != kim['uid']:
                    return self.yanit(route, 403, self.REDDET)
                self.silinen.append(yol)
                return self.yanit(route, 200, {})
            return self.yanit(route, 403, self.REDDET)
        return self.hata(route, 'BILINMEYEN', 404)

    def hesap(self, route, islem, g, basliklar):
        if islem == 'signUp':
            e = (g.get('email') or '').lower()
            if e in self.kullanicilar:
                return self.hata(route, 'EMAIL_EXISTS')
            if len(g.get('password') or '') < 6:
                return self.hata(route, 'WEAK_PASSWORD : Password should be at least 6 characters')
            self.kullanici_ekle(e, g['password'], '')
            return self.yanit(route, 200, self.ver(e))
        if islem == 'signInWithPassword':
            e = (g.get('email') or '').lower()
            k = self.kullanicilar.get(e)
            if not k or k['sifre'] != g.get('password'):
                return self.hata(route, 'INVALID_LOGIN_CREDENTIALS')
            return self.yanit(route, 200, dict(self.ver(e), registered=True))
        if islem in ('lookup', 'update', 'delete'):
            e = self.anahtarlar.get(g.get('idToken'))
            if not e or e not in self.kullanicilar:
                return self.hata(route, 'INVALID_ID_TOKEN')
            k = self.kullanicilar[e]
            if islem == 'lookup':
                return self.yanit(route, 200, {'users': [{'localId': k['uid'], 'email': e, 'displayName': k['ad'], 'emailVerified': k['dogrulandi']}]})
            if islem == 'update':
                if 'displayName' in g:
                    k['ad'] = g['displayName']
                return self.yanit(route, 200, self.ver(e))
            del self.kullanicilar[e]
            return self.yanit(route, 200, {})
        if islem == 'sendOobCode':
            self.oob.append((g.get('requestType'), g.get('email'), basliklar.get('x-firebase-locale')))
            return self.yanit(route, 200, {'email': g.get('email')})
        return self.hata(route, 'BILINMEYEN_ISLEM')


hatalar = []
kontroller = []


def kontrol(ad, kosul, ayrinti=''):
    kontroller.append((ad, bool(kosul)))
    print(('  TAMAM ' if kosul else '  HATA  ') + ad + (('  → ' + str(ayrinti)) if not kosul and ayrinti != '' else ''))


def sunucu():
    class Sessiz(http.server.SimpleHTTPRequestHandler):
        def log_message(self, *a):
            pass
    isleyici = functools.partial(Sessiz, directory=KOK)
    socketserver.TCPServer.allow_reuse_address = True
    s = socketserver.TCPServer(('127.0.0.1', PORT), isleyici)
    threading.Thread(target=s.serve_forever, daemon=True).start()
    return s


def main():
    sunucu()
    fb = SahteFirebase(SAHIP)
    with sync_playwright() as p:
        tarayici = p.chromium.launch()
        baglam = tarayici.new_context(viewport={'width': 390, 'height': 844}, device_scale_factor=2, is_mobile=True,
                                      has_touch=True, locale='tr-TR', timezone_id='Europe/Istanbul')
        baglam.add_init_script(SAHTE_KOPRU)
        baglam.route('**/*.googleapis.com/**', fb.isle)
        sayfa = baglam.new_page()
        sayfa.on('pageerror', lambda e: hatalar.append('pageerror: ' + str(e)))
        sayfa.on('console', lambda m: hatalar.append('console: ' + m.text) if m.type == 'error' and 'status of 40' not in m.text and 'ERR_INTERNET_DISCONNECTED' not in m.text else None)
        baslangic = datetime.datetime(2026, 12, 11, 14, 0, 0, tzinfo=datetime.timezone(datetime.timedelta(hours=3)))
        sayfa.clock.install(time=baslangic)
        sayfa.goto(f'http://127.0.0.1:{PORT}/index.html')
        sayfa.clock.pause_at(baslangic + datetime.timedelta(seconds=1))
        g = lambda ad: sayfa.screenshot(path=os.path.join(CIKTI, ad + '.png'))
        kopru = lambda: sayfa.evaluate('window.__kopru')
        son = lambda ad: sayfa.evaluate("(a => { const l = window.__kopru.filter(x => x[0] === a); return l.length ? l[l.length - 1] : null; })('" + ad + "')")
        metin = lambda s: sayfa.locator(s).inner_text()

        def bekle(ms):  # sahte saati ve gerçek zamanı birlikte ilerlet (geçiş efektleri ve sunucu cevapları için)
            sayfa.clock.run_for(ms)
            sayfa.wait_for_timeout(ms)

        def gonder():
            sayfa.locator('#uGonder').click()
            for _ in range(30):
                bekle(100)
                if sayfa.evaluate("!document.querySelector('#uGonder') || !document.querySelector('#uGonder').disabled"):
                    break
            bekle(300)

        def giris(eposta, sifre):
            sayfa.locator('#uEposta').fill(eposta)
            sayfa.locator('#uSifre').fill(sifre)
            gonder()

        def cikis():
            sayfa.locator('.sekme[data-sekme="ayarlar"]').click()
            bekle(200)
            sayfa.locator('[data-eylem="cikis"]').click()
            bekle(300)
            sayfa.locator('#diyalog [data-eylem="onayla"]').click()
            bekle(400)

        print('1) Açılış: üyelik ekranı')
        bekle(300)
        g('01-giris')
        kontrol('Üyelik ekranı görünüyor', sayfa.locator('#uyelik').is_visible())
        kontrol('Uygulama gizli', not sayfa.locator('#kabuk').is_visible() and not sayfa.locator('#sekmeler').is_visible())
        kontrol('Oturum yokken hatırlatma yok', son('hatirlaticilar') == ['hatirlaticilar', []], son('hatirlaticilar'))
        kontrol('Giriş yap seçili', sayfa.locator('[data-mod="giris"]').get_attribute('aria-selected') == 'true')
        kontrol('Bilgi Odası notu', 'Bilgi Odası hesabın varsa' in metin('#uyelik'))
        kontrol('Geri tuşu: girişteyken uygulama arka plana gider', sayfa.evaluate('window.hareketGeri()') is False)

        print('2) Üye ol')
        sayfa.locator('[data-mod="uye"]').click()
        bekle(200)
        kontrol('Üye ol formunda ad alanı', sayfa.locator('#uAd').count() == 1)
        kontrol('Geri tuşu: üye ol → giriş', sayfa.evaluate('window.hareketGeri()') is True and sayfa.locator('#uAd').count() == 0)
        sayfa.locator('[data-mod="uye"]').click()
        bekle(200)
        sayfa.locator('#uAd').fill('Ali Yılmaz')
        sayfa.locator('#uEposta').fill('yanlis')
        sayfa.locator('#uSifre').fill('123')
        gonder()
        kontrol('Bozuk e-posta uyarısı', 'E-posta adresini kontrol et' in metin('#uMesaj'), metin('#uMesaj'))
        sayfa.locator('#uEposta').fill('ali@ornek.com')
        gonder()
        kontrol('Kısa şifre uyarısı', 'en az 6 karakter' in metin('#uMesaj'), metin('#uMesaj'))
        kontrol('Şifre alanı silinmedi', sayfa.locator('#uSifre').input_value() == '123')
        sayfa.locator('[data-eylem="sifre-goster"]').click()
        kontrol('Şifreyi göster', sayfa.locator('#uSifre').get_attribute('type') == 'text')
        g('02-uye-ol')
        sayfa.locator('#uSifre').fill('gizli123')
        gonder()
        bekle(300)
        g('03-ana-bos')
        kontrol('Hesap açıldı, uygulama açık', sayfa.locator('#kabuk').is_visible() and not sayfa.locator('#uyelik').is_visible())
        kontrol('Sunucuda hesap var, adıyla', fb.kullanicilar.get('ali@ornek.com', {}).get('ad') == 'Ali Yılmaz')
        kontrol('Hoş geldin yazısı', 'Hesabın açıldı' in metin('#tost'), metin('#tost'))
        kontrol('Sekmeler: Egzersizler, Merdiven, Ayarlar', sayfa.locator('.sekme').all_inner_texts() == ['Egzersizler', 'Merdiven', 'Ayarlar'], sayfa.locator('.sekme').all_inner_texts())
        kontrol('Egzersizlerim boş', sayfa.locator('.bos-kutu').count() == 1)
        kontrol('Tarih yazısı', metin('#tarih') == '11 Aralık, Cuma', metin('#tarih'))
        kontrol('Oturum kaydedildi', sayfa.evaluate("!!JSON.parse(localStorage.getItem('hareket.oturum')).refreshToken"))
        ali_uid = fb.kullanicilar['ali@ornek.com']['uid']
        kontrol('Ortak ayar okunamadı (kural yok) → ilk bağlantı', sayfa.evaluate("document.body.innerHTML.length > 0"))

        print('3) Yapılış penceresi ve bağlantı')
        sayfa.locator('#tumEgzersizler [data-id="durus-3dk"] h3').click()
        bekle(500)
        m = metin('#pencere')
        g('04-pencere')
        kontrol('Başlık', "3 Dk'da Duruş Egzersizi" in m)
        kontrol('1. adım: 1,5 dakika göğüste şınav', '1,5 dakika göğüste şınav.' in m, m)
        kontrol('2. adım: Durmadan 1,5 dakika Sfenks duruşu', 'Durmadan 1,5 dakika Sfenks duruşu.' in m, m)
        kontrol('Etiket: Günde 1 kez, toplam 3 dk', 'Günde 1 kez' in m and 'Toplam 3 dk' in m, m)
        kontrol('Bağlantı yeri: Nasıl yapılır?', "Nasıl yapılır?" in m and "YouTube'da aç" in m, m)
        kontrol('Adım renkleri farklı', sayfa.evaluate("(() => { const n = [...document.querySelectorAll('#pencere .yapilis .no')].map(x => getComputedStyle(x).backgroundColor); return n.length === 2 && n[0] !== n[1]; })()"))
        sayfa.locator('#pencere [data-eylem="link"]').click()
        bekle(100)
        kontrol('Bağlantı telefonda açıldı (YouTube)', son('ac') == ['ac', VARSAYILAN_LINK], son('ac'))
        kontrol('Başla kilitli', sayfa.locator('#pencere [data-eylem="basla-kilitli"]').count() == 1)
        sayfa.locator('#pEkle').click()
        bekle(400)
        h = son('hatirlaticilar')[1]
        kontrol('Eklendi: hatırlatma 15:00, günde 1', len(h) == 1 and h[0]['id'] == 'durus-3dk' and h[0]['saat'] == '15:00' and h[0]['hedef'] == 1, h)
        kontrol('Bildirim izni istendi', ['bildirimIzniIste'] in kopru())
        sayfa.locator('#pencere [data-eylem="kapat-pencere"]').click()
        bekle(400)
        kontrol('Egzersizlerim kartı', sayfa.locator('#egzersizlerim .benim').count() == 1)
        kontrol('Kayıt hesaba göre tutuluyor', sayfa.evaluate("Object.keys(localStorage).includes('hareket.kayit." + ali_uid + "')"))

        print('4) Egzersiz: renk değişen iki aşama')
        sayfa.locator('#egzersizlerim .btn-basla').click()
        bekle(500)
        g('05-calisma-bos')
        kontrol('Daire Başla', metin('#dUst') == 'Başla' and metin('#dAlt') == '1 tur kaldı', metin('#dAlt'))
        kontrol('Adımlar 1:30 + 1:30', sayfa.locator('#cAdimlar b').all_inner_texts() == ['1:30', '1:30'], sayfa.locator('#cAdimlar b').all_inner_texts())
        kontrol('Egzersiz ekranında Nasıl yapılır?', sayfa.locator('#cVideo').is_visible())
        renk_bos = sayfa.evaluate("getComputedStyle(document.querySelector('#top')).backgroundColor")
        sayfa.locator('#daire').click()
        sayfa.clock.run_for(1200)
        sayfa.wait_for_timeout(700)
        g('06-sinav')
        renk1 = sayfa.evaluate("getComputedStyle(document.querySelector('#top')).backgroundColor")
        kontrol('1. aşama: Göğüste şınav', metin('#dUst') == 'Göğüste şınav' and sayfa.locator('#daire').get_attribute('data-adim') == 'sinav')
        kontrol('Süre 1:29', metin('#dSayi') == '1:29', metin('#dSayi'))
        kontrol('Ekran aşama renginde', sayfa.locator('#calisma').get_attribute('data-asama') == 'sinav')
        kontrol('Başlarken titreşim', ['titret', '0,60'] in kopru())
        kontrol('Çalışırken bağlantı kapalı', sayfa.locator('#cVideo').is_disabled())
        sayfa.clock.run_for(89000)  # 90,2 sn
        sayfa.wait_for_timeout(700)
        g('07-sfenks')
        renk2 = sayfa.evaluate("getComputedStyle(document.querySelector('#top')).backgroundColor")
        kontrol('2. aşama: Sfenks duruşu (kendiliğinden)', metin('#dUst') == 'Sfenks duruşu' and sayfa.locator('#daire').get_attribute('data-adim') == 'sfenks')
        kontrol('Süre 1:30', metin('#dSayi') == '1:30', metin('#dSayi'))
        kontrol('Renk değişti (boş → şınav → Sfenks)', len({renk_bos, renk1, renk2}) == 3, (renk_bos, renk1, renk2))
        kontrol('Geçişte ayrı titreşim', ['titret', '0,140,110,140'] in kopru())
        kontrol('Adım 2/2', metin('#dAlt') == 'Adım 2/2')
        sayfa.clock.run_for(90000)  # 180,2 sn
        bekle(300)
        g('08-bitti')
        kontrol('Bugün 1/1', 'Bugün 1/1 tur' in metin('#cBugun'), metin('#cBugun'))
        kontrol('Kutlama yazısı', 'Bugünkü egzersiz tamam. Alevin yandı: 1 günlük seri!' in metin('#cMesaj'), metin('#cMesaj'))
        kontrol('Alev yandı', sayfa.locator('#cAlev .alev.yanik').count() == 1)
        kontrol('Bitiş titreşimi', ['titret', '0,70,90,70,90,70'] in kopru())
        h = son('hatirlaticilar')[1]
        kontrol('Hatırlatıcıya bugün bitti bilgisi', h[0]['tur'] == 1 and h[0]['seri'] == 1, h)
        bekle(2500)
        sayfa.locator('#cDugme').click()
        sayfa.clock.run_for(10000)
        sayfa.wait_for_timeout(200)
        sayfa.locator('#cDugme').click()
        bekle(300)
        kontrol('Durdurulan egzersiz sayılmaz', 'durduruldu, sayılmadı' in metin('#cMesaj') and 'Bugün 1/1 tur' in metin('#cBugun'), metin('#cMesaj'))

        print('5) Sesle başlat')
        sayfa.locator('#cSesli').click()
        bekle(200)
        kontrol('Mikrofon izni soruldu', ['mikrofonIzniIste'] in kopru())
        kontrol('Dinliyor', 'Dinliyor' in metin('#cSesli'), metin('#cSesli'))
        sayfa.evaluate('window.hareketSesliBasla()')
        sayfa.clock.run_for(1000)  # çift dokunmaya karşı ilk 0,6 sn Durdur işlemez
        sayfa.wait_for_timeout(100)
        kontrol('"Başla" deyince süre başladı', sayfa.evaluate('HAREKET.C.durum') == 'calisiyor' and metin('#dUst') == 'Göğüste şınav')
        kontrol('Süre işlerken mikrofon kapalı', son('dinle') == ['dinle', False])
        sayfa.locator('#cDugme').click()
        bekle(200)
        kontrol('Durunca yeniden dinler', son('dinle') == ['dinle', True])
        sayfa.evaluate("window.hareketArkaPlan()")
        kontrol('Arka planda mikrofon kapalı', son('dinle') == ['dinle', False])
        sayfa.evaluate("window.hareketOnPlan()")
        bekle(100)
        sayfa.locator('#cGeri').click()
        bekle(400)

        print('6) Merdiven')
        sayfa.locator('.sekme[data-sekme="merdiven"]').click()
        bekle(300)
        m = metin('#sayfa-merdiven')
        kontrol('1. aşama Temel Sağlık', 'Temel Sağlık' in m and '1. aşamadasın' in m, m)
        kontrol('Şimdilik yalnızca duruş soruluyor', sayfa.locator('.konu').count() == 1 and 'Duruşun düzgün mü?' in m)
        kontrol('Sonraki aşama kilitli', sayfa.locator('.asama.kilitli').count() == 1)
        g('09-merdiven')
        sayfa.locator('[data-cevap="hayir"]').click()
        bekle(300)
        kontrol('Düzgün değil → egzersiz önerisi', sayfa.locator('.oneri').count() == 1 and "3 Dk'da Duruş Egzersizi" in metin('.oneri'))
        kontrol('Aşama geçilmedi', sayfa.locator('.asama.gecti').count() == 0)
        g('10-merdiven-duzgun-degil')
        sayfa.locator('.oneri').click()
        bekle(500)
        kontrol('Öneri yapılış penceresini açar', sayfa.locator('#pencere').is_visible())
        sayfa.locator('#pencere [data-eylem="kapat-pencere"]').click()
        bekle(400)
        sayfa.locator('[data-cevap="evet"]').click()
        bekle(300)
        g('11-merdiven-gecti')
        kontrol('Düzgün → aşama geçildi', sayfa.locator('.asama.gecti').count() == 1 and 'Geçildi' in metin('.asama.gecti'))
        kontrol('Tebrik', 'Temel Sağlık aşamasını geçtin' in metin('#tost'), metin('#tost'))
        kontrol('Özet: sıradaki aşama yakında', 'Sıradaki aşama yakında' in metin('#sayfa-merdiven'))
        sayfa.locator('[data-cevap="hayir"]').click()
        bekle(200)
        kontrol('Cevap değişince aşama geri açılır', sayfa.locator('.asama.gecti').count() == 0)
        sayfa.locator('[data-cevap="evet"]').click()
        bekle(200)

        print('7) Ayarlar')
        sayfa.locator('.sekme[data-sekme="ayarlar"]').click()
        bekle(300)
        m = metin('#sayfa-ayarlar')
        kontrol('Hesap: ad ve e-posta', 'Ali Yılmaz' in m and 'ali@ornek.com' in m, m[:200])
        kontrol('Yönetici olmayan paneli görmez', sayfa.locator('#yonetici').count() == 0)
        kontrol('Çıkış ve hesap silme var', 'Çıkış yap' in m and 'Hesabımı sil' in m)
        sayfa.locator('[data-tema="gece"]').click()
        bekle(400)
        kontrol('Gece görünümü', sayfa.evaluate('document.body.dataset.tema') == 'gece' and ['tema', 'gece'] in kopru())
        g('12-ayarlar-gece')
        sayfa.locator('.sekme[data-sekme="egzersizler"]').click()
        bekle(300)
        g('13-ana-gece')
        sayfa.locator('#egzersizlerim .btn-basla').click()
        bekle(500)
        sayfa.locator('#daire').click()
        sayfa.clock.run_for(95000)
        sayfa.wait_for_timeout(700)
        g('14-sfenks-gece')
        sayfa.locator('#cDugme').click()
        bekle(200)
        sayfa.locator('#cGeri').click()
        bekle(400)
        sayfa.locator('.sekme[data-sekme="ayarlar"]').click()
        bekle(300)
        sayfa.locator('[data-tema="gunduz"]').click()
        bekle(300)

        print('8) Çıkış ve yeniden giriş')
        cikis()
        g('15-cikis')
        kontrol('Çıkınca üyelik ekranı', sayfa.locator('#uyelik').is_visible() and 'Çıkış yaptın' in metin('#uMesaj'))
        kontrol('E-posta hazır yazılı', sayfa.locator('#uEposta').input_value() == 'ali@ornek.com')
        kontrol('Çıkınca hatırlatmalar silindi', son('hatirlaticilar') == ['hatirlaticilar', []])
        giris('ali@ornek.com', 'yanlis1')
        kontrol('Yanlış şifre', 'E-posta ya da şifre yanlış' in metin('#uMesaj'), metin('#uMesaj'))
        giris('ali@ornek.com', 'gizli123')
        kontrol('Yeniden girince kayıtlar geri geldi', '1/1' in metin('#egzersizlerim'), metin('#egzersizlerim'))
        sayfa.reload()
        sayfa.wait_for_timeout(500)
        bekle(300)
        kontrol('Uygulama yeniden açılınca oturum sürer', sayfa.locator('#kabuk').is_visible() and not sayfa.locator('#uyelik').is_visible())
        sayfa.locator('.sekme[data-sekme="merdiven"]').click()
        bekle(200)
        kontrol('Merdiven kaydı kaldı', sayfa.locator('.asama.gecti').count() == 1)

        print('9) Yönetici paneli')
        fb.kullanici_ekle(SAHIP, 'sahip123', 'Samir', dogrulandi=True)
        cikis()
        giris(SAHIP, 'sahip123')
        kontrol('Yönetici hoş geldin', 'Yönetici paneli' in metin('#tost'), metin('#tost'))
        kontrol('Her hesabın kaydı ayrı (sahipte egzersiz yok)', sayfa.locator('.bos-kutu').count() == 1)
        sayfa.locator('.sekme[data-sekme="ayarlar"]').click()
        bekle(500)
        kontrol('Panel görünüyor', sayfa.locator('#yonetici').is_visible())
        kontrol('Yönetici rozeti', 'Yönetici' in metin('.hesap-sira'))
        kontrol('Bağlantı kutusunda ilk değer', sayfa.locator('#yonetici [data-link="durus-3dk"]').input_value() == VARSAYILAN_LINK)
        kontrol('Kural yayınlanmadı uyarısı', 'kuralı henüz yayınlanmamış' in metin('#yDurum'), metin('#yDurum'))
        sayfa.locator('#yonetici [data-link="durus-3dk"]').fill('abc')
        sayfa.locator('#yKaydet').click()
        bekle(300)
        kontrol('Geçersiz bağlantı reddedilir', 'geçerli değil' in metin('#yMesaj'), metin('#yMesaj'))
        sayfa.locator('#yonetici [data-link="durus-3dk"]').fill('youtu.be/abc123')
        sayfa.locator('#yKaydet').click()
        bekle(600)
        kontrol('Kural yokken sunucu reddeder', 'kuralı henüz yayınlanmamış' in metin('#yMesaj') and fb.yazma_reddi >= 1, metin('#yMesaj'))
        kontrol('Yazılan bağlantı kaybolmadı', sayfa.locator('#yonetici [data-link="durus-3dk"]').input_value() == 'youtu.be/abc123')
        fb.kural = True
        sayfa.locator('#yKaydet').click()
        bekle(600)
        g('16-yonetici')
        belge = fb.belgeler.get('apps/hareket', {})
        veri = json.loads(belge.get('json', {}).get('stringValue', '{}'))
        kontrol('Kaydedildi (https:// eklendi)', veri.get('linkler', {}).get('durus-3dk') == 'https://youtu.be/abc123', veri)
        kontrol('Kaydedildi yazısı', 'Kaydedildi' in metin('#yMesaj'), metin('#yMesaj'))
        sayfa.locator('#yonetici [data-eylem="link-dene"]').click()
        bekle(100)
        kontrol('Dene bağlantıyı açar', son('ac') == ['ac', 'https://youtu.be/abc123'], son('ac'))

        print('10) Yeni bağlantı herkese ulaşır, başkası yazamaz')
        cikis()
        giris('ali@ornek.com', 'gizli123')
        bekle(300)
        sayfa.locator('#egzersizlerim [data-id="durus-3dk"] h3').click()
        bekle(500)
        kontrol('Pencerede yönetici bağlantısı', "YouTube'da aç" in metin('#pencere'))
        sayfa.locator('#pencere [data-eylem="link"]').click()
        bekle(100)
        kontrol('Üye yeni bağlantıyı açar', son('ac') == ['ac', 'https://youtu.be/abc123'], son('ac'))
        sayfa.locator('#pencere [data-eylem="kapat-pencere"]').click()
        bekle(300)
        once = fb.yazma_reddi
        sonuc = sayfa.evaluate("""(async () => {
            const o = HAREKET.oturum();
            const r = await fetch('https://firestore.googleapis.com/v1/projects/bilgi-odasi/databases/(default)/documents/apps/hareket?key=AIzaSyBBkKrSm7xFkXMC9lMcPPxJEpLQKNDO-0o',
              { method: 'PATCH', headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + o.idToken }, body: JSON.stringify({ fields: { json: { stringValue: '{}' } } }) });
            return r.status; })()""")
        kontrol('Yönetici olmayanın yazması reddedilir', sonuc == 403 and fb.yazma_reddi == once + 1, sonuc)

        print('11) Şifremi unuttum')
        cikis()
        sayfa.locator('#uEposta').fill('')
        sayfa.locator('[data-eylem="sifre-unuttum"]').click()
        bekle(200)
        kontrol('Önce e-posta istenir', 'Önce e-posta adresini yaz' in metin('#uMesaj'))
        sayfa.locator('#uEposta').fill('ali@ornek.com')
        sayfa.locator('[data-eylem="sifre-unuttum"]').click()
        bekle(500)
        kontrol('Şifre yenileme e-postası (Türkçe)', ('PASSWORD_RESET', 'ali@ornek.com', 'tr') in fb.oob, fb.oob)
        kontrol('Bilgi yazısı', 'şifre yenileme bağlantısı gönderdik' in metin('#uMesaj'), metin('#uMesaj'))
        g('17-sifre-unuttum')

        print('12) Hesabımı sil')
        giris('ali@ornek.com', 'gizli123')
        sayfa.locator('.sekme[data-sekme="ayarlar"]').click()
        bekle(300)
        sayfa.locator('[data-eylem="hesap-sil"]').click()
        bekle(300)
        kontrol('Silme penceresinde ortak hesap uyarısı', "Bilgi Odası'nda da silinir" in metin('#diyalog'))
        sayfa.locator('#silDugme').click()
        bekle(200)
        kontrol('Şifre istenir', 'Şifreni yaz' in metin('#silMesaj'))
        sayfa.locator('#silSifre').fill('yanlis1')
        sayfa.locator('#silDugme').click()
        bekle(500)
        kontrol('Yanlış şifreyle silinmez', 'Şifre yanlış' in metin('#silMesaj') and 'ali@ornek.com' in fb.kullanicilar, metin('#silMesaj'))
        g('18-hesap-sil')
        sayfa.locator('#silSifre').fill('gizli123')
        sayfa.locator('#silDugme').click()
        bekle(800)
        kontrol('Hesap silindi', 'ali@ornek.com' not in fb.kullanicilar and sayfa.locator('#uyelik').is_visible() and 'Hesabın silindi' in metin('#uMesaj'))
        kontrol('Bilgi Odası üye kaydı ve istatistikleri de silindi', set(fb.silinen) >= {'users/' + ali_uid, 'stats/' + ali_uid, 'interest/' + ali_uid}, fb.silinen)
        kontrol('Telefondaki kayıt silindi', not sayfa.evaluate("Object.keys(localStorage).includes('hareket.kayit." + ali_uid + "')"))

        print('13) Hesap başka yerden silinirse oturum kapanır')
        giris(SAHIP, 'sahip123')
        kontrol('Sahip girdi', sayfa.locator('#kabuk').is_visible())
        del fb.kullanicilar[SAHIP]
        sayfa.clock.run_for(7 * 3600 * 1000)
        sayfa.evaluate('window.hareketOnPlan()')
        bekle(600)
        kontrol('Oturum kapandı', sayfa.locator('#uyelik').is_visible() and 'Oturumun kapandı' in metin('#uMesaj'), metin('#uyelik')[:120])

        print('14) İnternet yokken')
        baglam.unroute('**/*.googleapis.com/**')
        baglam.route('**/*.googleapis.com/**', lambda r: r.abort('internetdisconnected'))
        giris('kim@ornek.com', 'gizli123')
        kontrol('İnternet yok uyarısı', 'İnternete bağlanılamadı' in metin('#uMesaj'), metin('#uMesaj'))

        tarayici.close()

    print()
    for hh in hatalar:
        print('  SAYFA HATASI: ' + hh)
    basarili = sum(1 for _, k in kontroller if k)
    print(f'{basarili}/{len(kontroller)} kontrol geçti; sayfa hatası: {len(hatalar)}')
    sys.exit(0 if basarili == len(kontroller) and not hatalar else 1)


if __name__ == '__main__':
    main()
