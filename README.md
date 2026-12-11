# Hareket

Spor ve temel sağlık egzersizleri uygulaması. SRA Atölye. Nefes uygulamasıyla aynı yapıda, lacivert görünümlü.

- **Üyelik gerekir.** Uygulama açılınca önce *Giriş yap / Üye ol* ekranı gelir. Hesap, Bilgi Odası ile ortak
  SRA Atölye hesabıdır (aynı Firebase projesi: `bilgi-odasi`); aynı e-posta ve şifre iki uygulamada da geçer.
  *Şifremi unuttum*, *Çıkış yap* ve Google Play'in istediği *Hesabımı sil* vardır. Sunucuda yalnızca ad ve e-posta durur.
- **Sekmeler:** solda *Egzersizler*, ortada *Merdiven*, sağda *Ayarlar*.
- **Egzersizler:** üstte *Egzersizlerim*, altta *Tüm Egzersizler* (Ekle / Ekli). Kutuya dokununca yapılış penceresi açılır.
  İlk egzersiz **3 Dk'da Duruş Egzersizi**: 1,5 dakika göğüste şınav (turuncu), ardından durmadan 1,5 dakika Sfenks duruşu (mor).
  Aşama değişince daire ve ekran rengi döner, ses ve titreşimle haber verilir. **Sesle başlat** açıkken “Başla” demek yeter.
  Alev, günlük hedefin (varsayılan günde 1 kez) art arda kaç gün tamamlandığını gösterir. Günlük bildirim varsayılan 15:00.
- **Nasıl yapılır? bağlantısı:** yapılış penceresinde ve egzersiz ekranında. YouTube bağlantısı YouTube'da açılır.
- **Merdiven:** aşamalar alt alta. 1. aşama *Temel Sağlık*; şimdilik tek konu: “Duruşun düzgün mü?”.
  Konuların hepsi “Düzgün” işaretlenince aşama geçilir. Yeni konu (ör. fibromiyalji) ya da aşama `index.html` içindeki
  `MERDIVEN` listesine eklenir.
- **Yönetici paneli** (Ayarlar'ın altında, yalnızca e-postası doğrulanmış sahip hesabında görünür): egzersizlerin
  “Nasıl yapılır?” bağlantıları. Kaydedilen bağlantı Firestore'da `apps/hareket` belgesine yazılır ve uygulamayı açan
  herkese ulaşır (yeni sürüm gerekmez). Uygulamada sahibin e-postası değil, yalnızca SHA-256 parmak izi vardır.
- Egzersiz ve merdiven kayıtları telefonda, her hesap için ayrı tutulur.

## Sunucu kuralı

Firestore kuralları tek dosyadır ve Bilgi-Odasi deposundaki `firestore.rules` dosyasında durur (`apps/{uygulama}` bölümü:
herkes okur, yalnızca sahip yazar). Kural yayınlanmadan da uygulama çalışır; bağlantı olarak uygulamadaki ilk değer görünür,
yönetici panelinde “kural henüz yayınlanmamış” yazar.

## Telefona kurmak

1. Deponun **Releases** sayfasını aç.
2. En üstteki **Hareket-1.0.N.apk** dosyasını indirip aç.
3. "Bilinmeyen uygulamalar" uyarısı çıkarsa bu kaynağa izin ver ve **Yükle**'ye bas.

Yeni sürüm eskisinin üstüne kurulur; kayıtların silinmez.

## Yeni egzersiz eklemek

Uygulamanın kendisi tek bir sayfadır: `app/src/main/assets/index.html`. Egzersizler bu dosyadaki `EGZERSIZLER`
listesinde durur: adı, günde kaç kez yapılacağı, aşamaları (adı, süresi, rengi) ve yapılış yazısı.
İlk “Nasıl yapılır?” bağlantısı `VARSAYILAN_LINKLER` listesine yazılır; sonra yönetici panelinden değiştirilir.

## Teknik

Android kabuğu (`MainActivity`) sayfayı `https://appassets.androidplatform.net/` adresinden, telefonun içindeki
dosyalardan sunar; böylece Firebase'e giden istekler sıradan bir web sitesinden gidiyormuş gibi çalışır.

`main` dalına her yüklemede GitHub, APK'yı kendiliğinden derler ve Releases sayfasına koyar (Actions → Android APK).
Derleme hata verirse kaydı Issues'a yazılır.

Sayfa denemesi: `python3 test/ekran_test.py /tmp/hareket-ekran` (Playwright ile telefon boyutunda açar; sahte telefon köprüsü
ve kurallarıyla sahte Firebase takar; saati ileri sararak egzersizi, merdiveni, üyeliği ve yönetici panelini dener).
