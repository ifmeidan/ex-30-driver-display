# EX30 · 1.0.14 (36) araç testi

AAOS sürümü 1.0.14, derleme 36. Pi tarafındaki pi35 komutları ve ex30-35 klasörü aynı kaldı.

**Telefon erişim noktası · Termius · AAOS**

İlk tur için 20–30 dakika ayır. Şarj ve uyanış denemelerini ayrı bir oturumda da yapabilirsin. Bütün adımlar araç P konumundayken, hız sıfırken ve güvenli bir yerde uygulanır. Deney sırasında sürüş yapma.

**Öncelik telefon bağlantısı.** Müzik kesilirse, telefon düşerse veya görüşme sesi araçtan telefona geçerse saati not al. Companion’da **Batarya → Bluetooth → Kapat ve unut** ile yalnızca uygulamanın Pi bağlantısını kapat. Telefonu eşleşmeden çıkarma. Testi durdurup aşağıdaki bloğu çalıştır.

```sh
~/ex30-35/pi35 snap fail
~/ex30-35/pi35 pack
~/ex30-35/pi35 restore
```

Bu acil dönüş bloğu ilk kurulumdan sonra kullanılabilir. **Normal akışta şimdi çalıştırma.** Eski servis dönmezse 13. adımdaki servis kontrolüne geç.

## 01 · Telefon ve Pi bağlantısı

1. Telefonda mobil veriyi ve kendi parola korumalı erişim noktanı aç. Mümkünse daha önce Pi’ye kaydettiğin ad ve parolayı kullan. Hedefli Wi-Fi testi için WPA2-PSK destekli bir profil seç. Ağın kendiliğinden kapanmasını önle. Bilmediğin istemcilerin ağa katılmasına izin verme.
2. Pi’nin telefon ağına katılmasını bekle. Erişim noktasındaki bağlı cihazlar listesinden **Pi’nin IPv4 adresini** bul. Görünmüyorsa Termius’taki mevcut Pi kaydını veya daha önce kullandığın yerel cihaz adını dene. Termius’ta bu IP, SSH portu 22 ve mevcut Pi kullanıcınla bağlan. Farklı SSH portu kullanıyorsan kayıtlı olanı koru.
3. Mac mini bu sohbeti ve kılavuzu açmak için. Aşağıdaki komutları **Pi’ye bağlı Termius oturumuna** yapıştır. Her kutuyu ayrı çalıştır. Oturum yeniden açılırsa önceki dizine dönmen gerekmez.

```sh
whoami
date
ip -4 -brief addr show scope global
iw dev | grep -E 'Interface|type '
systemctl show driver-display -p User -p ActiveState -p WorkingDirectory
systemctl is-active bluetooth rfcomm-bind
test -e /dev/rfcomm0 && echo RFCOMM_OK || echo RFCOMM_EKSIK
getent ahostsv4 github.com | head -1
```

**Beklenen** — Wi-Fi arayüzünde `type managed`, telefonun verdiği IP, etkin `driver-display`, `bluetooth`, `rfcomm-bind` ve `RFCOMM_OK`. Kullanıcı servis kullanıcısıyla aynı olmalı. Pi adresini özel olarak not et. `/24` ekini kullanma. Telefonun ağ geçidi adresini yazma. Saat çok yanlışsa Git ve paket indirme sorun çıkarabilir.

**Pi kendi Wi-Fi ağını yayıyorsa** `type AP` görürsün. Tek Wi-Fi arayüzünde ağı değiştirmen SSH’ı koparabilir. Pi eskiden yalnızca kendi ağında çalışıyorsa telefon erişim noktasını açmak tek başına yeterli olmayabilir. Mevcut bağlantını koru. İnternet yoksa 13. adımdaki çevrimdışı seçeneği kullan. `install_pi_ap.sh`, `setup_lite.sh`, tekrar eşleştirme, Bluetooth yeniden başlatma veya ikinci OBD okuyucusu çalıştırma.

## 02 · Test dalını ayrı dizine al

Mevcut servis dizininde dal değiştirmiyoruz. Aşağıdaki komut yeni bir kopya oluşturur. Daha önce aynı kopyayı kurduysan doğrudan sonraki kutuya geç.

```sh
git clone --depth 1 --single-branch --branch feat/aaos-battery-lab-ble https://github.com/ifmeidan/ex-30-driver-display.git "$HOME/ex30-35"
```

```sh
~/ex30-35/pi35 check
```

**Beklenen** — `CHECK OK`, özgün servis dizini ve Python/Qt sürümleri. `STOP`, farklı servis kullanıcısı, özel başlatma komutu veya eksik ortam görürsen devam etme. Bu çıktıyı ilet. `check` çalışır durumdaki Bluetooth ya da OBD bağlantısını tek başına kanıtlamaz.

## 03 · Paketleri hazırla ve başlangıç durumunu kaydet

```sh
~/ex30-35/pi35 prep
```

**Beklenen** — `PREP OK`. Pi gerekli ek Python paketlerini sadece test dizinine kurar. Mevcut sanal ortama paket yazmaz. Özel BLE kodunu oluşturur veya mevcut kodu korur. Bu adım gösterge servisini değiştirmez. Paket indirmesi başarısızsa 04’teki Wi-Fi seçeneğiyle devam edebilirsin.

Telefonun normal şekilde araca otomatik bağlanmasını bekle. Bluetooth üzerinden bir müzik parçası çal. Mümkünse kısa, normal bir telefon görüşmesi yapıp sesi araçtan duyduğunu kontrol et. **Not 03** — Telefon modeli, işletim sistemi, araç yazılım sürümü, müzik ve görüşme sonucu. Telefon numarası, rehber veya bildirim fotoğrafı gerekmiyor.

AAOS’ta **EX30 Companion → Ekranı ayarla → Wi-Fi tanılama** aç. Üstte **Derleme 36** görünmeli. Araç başlatıcısı İngilizceyse **Set up display** ve **Battery** adlarını görebilirsin. 34 veya 35 görünüyorsa güncelleme henüz cihaza ulaşmamış. Companion’ın önceki Pi adresi, Wi-Fi ağ adı ve varsa Haritalar ayarını kendin için not et. Profil değişince eski parolayı yeniden girmen gerekebilir.

**Foto 03** — Derleme 36 yazısı ve en yeni Wi-Fi olayları. BLE daha önce kaydedilmişse ilk Wi-Fi denemesinden önce yalnızca Companion’daki **Kapat ve unut** seçeneğini kullan.

## 04 · Geçici gösterge servisini başlat

**PREP OK gördüysen bu kutuyu çalıştır.** Ekran kısa süre kapanabilir ve OBD seri bağlantısı yeniden açılır. Sudo sorarsa Pi kullanıcısının parolasını gir. Komutu başına sudo eklemeden çalıştır.

```sh
~/ex30-35/pi35 start
```

**Sadece BLE paketleri kurulamadıysa alternatif kutu** — Bu durumda 07–09’u atla.

```sh
~/ex30-35/pi35 wifi
```

**Beklenen** — `TEST ACTIVE`, `test_active= True`, `listening on` ve araç uyanıksa `OBD2 polling started`. BLE etkin başlatmada `BLE battery service advertising` beklenir. Bu son satır, Pi’nin yayın yaptığını gösterir. İlk anda AAOS henüz bağlı olmadığı için `source= none` veya boş ölçümler normaldir.

Yardımcı araç mevcut `driver-display` servisi için geçici bir [systemd yapılandırması](https://www.freedesktop.org/software/systemd/man/latest/systemd.unit.html) uygular. Yalnızca bir gösterge servisi çalışır. Desteklenen düzende mevcut `--aaos-nav` seçeneği korunur. Yeni kayıtlar ve yolculuk durumu test kopyasında kalır. Açılış denetimi başarısız olursa eski servise dönmeyi dener. SSH kapanırsa geri dönüş otomatik gerçekleşmez. Pi yeniden başlarsa geçici yapılandırma kalkar. 02’deki `check` ile durumu doğrula.

## 05 · AAOS araç izinleri ve canlı ekran

1. Aracı P’de ve ekranı açık tut. Companion’ın araç verileri, enerji ve hız izinlerini kontrol et. Uygulama açıklama gösterirse **İzin ver** seç. **Batarya verilerine erişim izni ver** düğmesi çıkarsa kullan. Mevcut Haritalar veya bildirim erişimini değiştirmene gerek yok.
2. **Batarya → Canlı** aç. AAOS’un sağladığı şarj, menzil, enerji, nominal ve kullanılabilir kapasite, şarj hedefi, AC akım sınırı ve gücü incele. Desteklenmeyen alanlarda çizgi normal olabilir. AC sınırı o an çekilen akımdan farklıdır.
3. İstersen **Demo** ile ekranı kontrol et. Gerçek testten önce **Demoyu kapat**. Sarı DEMO bandı kaybolmalı. Demo verileri ölçüm kabul edilmez.

**Foto 05** — Canlı sayfasının tamamı. Eksik alanları da göster. Hangi iznin reddedildiğini veya P’de ekranın açılmadığını ayrıca not et.

## 06 · Yalnız Wi-Fi ile iki yönü doğrula

1. AAOS’un sistem Wi-Fi ayarlarında telefonun erişim noktasına katıl. Otomatik bağlantıyı aç. Pi de aynı telefon ağında kalmalı. Telefonun Bluetooth bağlantısını kontrol et.
2. **Companion → Ekranı ayarla → Wi-Fi ayarları**. Pi adresine 01’deki IPv4’ü yaz. Port, `http://` veya `/24` ekleme. Ağ adına telefonun erişim noktası adını büyük küçük harfleriyle tam gir. **WPA2 şifresi gerekiyor** seçili olsun. Kayıtlı doğru profil korunuyorsa parola alanını boş bırakabilirsin. Diğer durumda telefonun erişim noktası parolasını gir. **Kaydet ve bağlan** seç.
3. Gerekirse araçta Wi-Fi ekleme ve bağlantı isteğini parkta onayla. Araç konumunu aç. Adı kayıtlı ağda arka plan taraması için **Ayarlar → Uygulamalar → EX30 Companion → İzinler → Konum** altında tam konum ve her zaman erişim ver. Menü araç sürümüne göre değişebilir. **Ağ adı boşsa** seçili sistem ağı üzerinden TCP denenir, hedefli Wi-Fi testi çalışmaz.
4. Companion’da Bluetooth hâlâ kapalıyken **Batarya → Canlı** aç. İlk veriler geldikten sonra P’de **60–90 saniye** bekle. **Test** sekmesine geç.

```sh
~/ex30-35/pi35 snap wifi
```

**Başarı** — Pi’de `tcp= True`, `source= tcp`, `parked= True`, `missing= []` ve başarılı ek okumalar. AAOS’ta **OBD · Wi-Fi ile … sn önce** ve dolu OBD değerleri. Bu iki gözlem birlikte iki yönü gösterir. Yalnız uygulama ana sayfasında “Bağlı” görmen yeterli değil.

**Foto 06A** — Wi-Fi tanılamada `Pi TCP connected and hello sent` ve önceki birkaç satır. **06B** — Canlı ekran, üstte Wi-Fi etiketi. **06C** — Test tablosu ve ham DID yanıtları. Sığmazsa kaydırıp iki foto çek. **06D** — Pi’de Test ekranı. Görünmüyorsa `snap wifi` çıktısını sakla.

## 07 · Telefon bağlıyken Wi-Fi ve BLE

Müziği başlat ve bağlı telefon simgesini kontrol et. Pi’de 04’te `start` kullandıysan aşağıdaki komut özel kodunu gösterir. **Bu komutun çıktısını fotoğraflama, paylaşma veya sohbete yapıştırma.**

```sh
~/ex30-35/pi35 key
```

1. AAOS’ta **Batarya → Bluetooth** aç. Pi’nin 32 haneli kodunu Companion’a bir kez gir. Bu, aracın sistem Bluetooth eşleştirme kodu değildir. Telefon ve araç panoları ayrıysa araç klavyesi gerekir. Pi’yi sistemden telefon veya ses cihazı olarak eşleştirme.
2. **Yalnızca BLE kullan** kutusunu **boş** bırak. Pi adresi kayıtlı değilse varsayılan olarak işaretli gelebilir. **Bağlan** seç ve **Yakındaki cihazlar** iznini ver.
3. En fazla 90 saniye gözle. **Bağlı · çift yönlü veri** ve **OBD · BLE ile … sn önce** yazılarını kontrol et. Müzik çalarken 30 saniye daha bekle.

```sh
~/ex30-35/pi35 snap mixed
```

**Başarı** — Pi’de `tcp= True` ve `source= tcp` kalırken son iki tam beş saniyelik aralıkta `writes_ok` ve `reads` sıfırdan büyük, `rejected=0`. AAOS batarya kartı BLE’yi tercih eder. Pi sürüş göstergesi güncel Wi-Fi verisini tercih eder. Bu fark normaldir.

**Foto 07** — AAOS Canlı sayfası, BLE durumu, veri kaynağı ve mümkünse telefon bağlantı simgesi. Notuna müzikte kopma, cızırtı, sesin telefona dönmesi veya yeniden eşleştirme isteği olup olmadığını ekle.

## 08 · Sadece BLE ve arka planda çalışma

1. **Batarya → Bluetooth** içinde kodu boş bırak. Kayıtlı kod kullanılır. **Yalnızca BLE kullan** kutusunu işaretle ve **Bağlan** seç.
2. Telefonun erişim noktası, telefon Bluetooth’u, Pi Wi-Fi bağlantısı ve Termius açık kalacak. Companion’ın Wi-Fi aktarımı ve Haritalar paylaşımı duraklar. Bağlantının gelmesini bekle. BLE verisi görünür olduktan sonra en az 20 saniye bekle.

```sh
~/ex30-35/pi35 snap only
```

**Başarı** — `tcp= False`, `source= ble`, `parked= True`, `missing= []`, canlı OBD verileri ve ilerleyen BLE sayaçları. Bu, AAOS’tan Pi’ye akışın da Bluetooth üzerinden sürdüğünü gösterir. **Foto 08A** — AAOS Test ekranı ve BLE etiketi.

3. Companion’ı normal şekilde arkaya al. Araç ekranında medya veya harita açık kalsın. Uygulamayı zorla durdurma, araç ekranını kapatma. Müzik çalarken **60 saniye boyunca Companion’a dönme**. Aşağıdaki kutuyu Termius’a yapıştır. İkinci çıktı gelene kadar bekle.

```sh
~/ex30-35/pi35 snap before
sleep 60
~/ex30-35/pi35 snap bg
```

4. Mümkünse normal bir telefon görüşmesi yap. Görüşmede müziğin durması normaldir. Çağrı sesinin araçta kalmasını ve bitince müziğin dönmesini kontrol et. Bağlantı düşerse kopma saatini not alıp acil dönüş bloğunu uygula. Deneyemediysen “denenmedi” yaz.

```sh
~/ex30-35/pi35 snap call
```

**Foto 08B** — Companion’a döndüğünde ilk Canlı görünümü. Son veri yaşını ve varsa yeniden bağlanma süresini kaydet. Başarılı arka plan kanıtı için uygulama kapalıyken geçen sürede ZIP’teki sayaçlar ve `source=ble` sürmeli. Yalnız geri döndüğünde bağlanması yeterli değildir.

## 09 · Wi-Fi’ye dönüş ve isteğe bağlı Pi Canlı ekranı

AAOS’ta **Batarya → Bluetooth** aç, kod alanını boş bırak, **Yalnızca BLE kullan** işaretini kaldır ve **Bağlan** seç. Wi-Fi bağlantısının geri gelmesini kontrol et. İki dakika içinde TCP dönmezse tanılama fotoğrafı çek. Pi adresi değişmiş olabilir.

```sh
~/ex30-35/pi35 snap rejoin
```

**Beklenen** — `tcp= True` ve `source= tcp`. **Foto 09A** — Companion ana sayfasındaki Pi ve Bluetooth durumları.

**İsteğe bağlı** — Pi’de Test yerine Canlı ekranı görmek için aşağıdaki kutu gösterge servisini kısa süre yeniden başlatır. Bunu arka plan ve telefon denemesi bittikten sonra yap. Yeniden bağlantıyı bekle. Pi ekranına dokunmak veya B tuşu seçilen park sayfası ile normal gösterge arasında geçiş yapar.

```sh
~/ex30-35/pi35 live
sleep 45
~/ex30-35/pi35 snap live
```

**Foto 09B** — Pi Canlı ekranı. Pi’de tekrar Test görünümüne dönmek için 04’teki `start` komutunu kullanabilirsin.

## 10 · Wi-Fi tanılama ve uyanış

**İlk turda otomatik bağlanmayı gözle.** Şarj kablosu takılıyken uygulama uyanık kalabilir. Gerçek uyku denemesini şarj dışında yap. BLE’yi ayrı tutmak için **Kapat ve unut** seç. Wi-Fi profili kalır, Pi koduyla daha sonra yeniden bağlanabilirsin.

1. Telefon erişim noktasını açık bırak. Uygulamayı arkaya al. Normal şekilde araçtan çıkıp kilitle. Araç ekranının gerçekten kapanmasını bekle. Telefon ve anahtarın yakınlığı uykuya geçişi etkileyebilir. Termius düşerse daha sonra yeniden bağlan.
2. Araca dönünce saati kaydet. **İlk 60 saniye Companion’ı açmadan** Pi’nin bağlanmasını ve telefonun otomatik dönmesini izle. Pi’nin enerjisi kesilmişse tekrar bağlanınca `~/ex30-35/pi35 check` çalıştır. `temporary override False` görürsen bu turu “Pi yeniden başladı” diye işaretle. Gerekirse 04 ile tekrar başlat. Aynı anda iki değişiklik olduğu için sonucu ayrı değerlendir.
3. **Ekranı ayarla → Wi-Fi tanılama** içinde en üstten başlayarak aşağı doğru fotoğraf çek. **Foto 10A–10C** — Üstte derleme, uyanıştan itibaren +saniyeler ve hemen önceki uyku satırı görünsün. En yeni kayıt üsttedir. Fotoğraflarda 1–2 satır üst üste binsin. Son 160 olay saklanır.

```sh
~/ex30-35/pi35 snap wake
```

**Satırların anlamı**

- `Bridge asleep` ardından `Bridge awake` gerçek uyku ve uyanış döngüsünü destekler. `Service already running · wake timer unchanged` tek başına yeni uyanış sayılmaz.
- Uyanışta kayıtlı ağ yoksa ilk planlı tarama **+30 saniye** civarında. `startScan accepted` Android’in talebi kabul ettiğini gösterir. Sistem ağı daha önce bulabilir.
- `Pi AP matched` sonrası otomatik katılım için **5 saniye** beklenir. `Exact Pi request submitted` hedefli bağlantı girişimi, `verified route held` ağ doğrulamasıdır. Hedefli istek **45 saniye** içinde sonuçlanmayabilir. Ret, hata ve zaman aşımı aynı satıra düşebilir.
- `Pi TCP connected and hello sent` uygulama bağlantısıdır. Pi’deki `hello v=1.0.14` ve dolu Wi-Fi dönüşüyle karşılaştır. Otomatik katılım hızlıysa hedefli istek satırlarının çıkmaması normaldir. Sonucu “otomatik katılım başarılı, hedefli yol denenmedi” yaz.

**İkinci tur, gerekirse** — Sadece araç tarafında test ağı için otomatik katılımı kısa süre kapatabiliyorsan bunu yap. Telefonun erişim noktasına dokunma. P’de araç Wi-Fi’sini kapatıp yeniden aç. Ağ kaybı sonrası keşif yaklaşık 10 saniyede başlayabilir. Android ağ isteği gösterirse onayla. Yaklaşık 90 saniye sonra tanılama ekranını çek ve aşağıdaki komutu çalıştır. Otomatik katılımı eski haline getir. Bu bir bağlantı kaybı testidir, uyku turundan ayrı değerlendir.

```sh
~/ex30-35/pi35 snap lost
```

## 11 · Batarya ölçümleri ve şarj

Parkta 60–90 saniye veri topla. Normal bir şarj oturumun varsa güç kararlı hale geldiğinde aynı ekranları tekrar çek. Yalnız bu test için şarj limitlerini değiştirmene veya aracı sürmene gerek yok. İkinci bir doluluk seviyesinde başka bir gün tekrarlayabilirsin.

```sh
~/ex30-35/pi35 snap charge
```

- **Foto 11A** — Araçtaki gerçek şarj yüzdesi ve varsa şarj gücü. **11B** — Canlı ekran, SoH, sıcaklıklar, 12 V ve akım. **11C** — Test ekranı ve ham DID satırları. Priz tipi, gösterge yüzdesi ve yaklaşık saati ekle.
- İlk hedef `4801` BMS yüzdesi ve `4803` gerilim yorumlarını test etmek. `4802` akımla eşzamanlı gerilimden çıkan gücü AAOS gücüyle karşılaştıracağız. Bu ekranda eksi şarj, artı tüketim yönü. Şarj istasyonunun gösterdiği güçle birebir eşitlik bekleme.
- `4907/4908` hücre uç değerleri, fark ve kimlikler. `496D` SoH, `4945` en sıcak sensör, `491B` ortalama sıcaklık, `4804` olası soğutma sıvısı, `ATRV` adaptör beslemesi. Tek örnekle sağlık veya birim doğrulaması yapmayacağız. Çizgi görülen alanı da fotoğrafla.
- evDash’i aynı OBD adaptörüne eşzamanlı bağlama. Şarj denenmediyse bu adımı atla.

## 12 · Kanıtları al ve eski servise dön

**Önce paketi oluştur.** Termius oturumu değiştirdiysen de aşağıdaki kutu çalışır.

```sh
~/ex30-35/pi35 snap end
~/ex30-35/pi35 pack
```

Termius’un SFTP görünümünde Pi ana dizininden komutun en altta yazdığı **ex30-35-…zip** dosyasını telefona indir. ZIP’te test sürümü, adım ve zaman işaretleri, filtrelenmiş bağlantı olayları, beş saniyelik BLE sayaçları ve batarya laboratuvarı verileri vardır. Ham uygulama, seyahat ve AAOS köprü logları, BLE kodu ve Wi-Fi parolası pakete girmez. Batarya verileri, ham test yanıtları ve zaman bilgileri içerir. Sadece burada paylaş. İki adet 2 MiB laboratuvar dosyası döner. Uzun ara vermeden veya yeni tura geçmeden önce paketle.

**Sonra normal kullanıma dön.** Companion’da **Bluetooth → Kapat ve unut** seç. 03’te not aldığın Wi-Fi profilini ve değiştirdiysen araç otomatik katılma ayarını geri yükle. Pi artık telefon ağındaysa henüz Pi’nin kendi erişim noktasına dönmesini bekleme. Aşağıdaki geri dönüş gösterge servisini kapsar. Telefon bağlantısı ve Pi üzerinde kayıtlı ağlar değişmez.

```sh
~/ex30-35/pi35 restore
systemctl show driver-display -p WorkingDirectory -p ActiveState -p NRestarts
```

**Beklenen** — `RESTORED` veya geçici ayar zaten kalktıysa `No test override`. 01’deki asıl dizin, `ActiveState=active` ve normal Pi göstergesi. Pi’deki kişisel anahtar tekrar denemek için korunur. Eski Pi yazılımında AAOS’un yeni OBD kartları boş kalabilir.

**Gönderilecekler** — ZIP, numaralı AAOS fotoğrafları, varsa Pi ekranı ve aşağıdaki kısa not. Kod, parola, konum, kişi adı, plaka, VIN ve telefon numarasını kadraj dışında tut. Sonuç çıkmayan adımları “denenmedi” diye işaretle.

```text
Araç yazılımı / telefon modeli / işletim sistemi =
Tarih ve yerel saat =
03 · Başlangıçta telefon, müzik, görüşme =
06 · Wi-Fi ilk veri süresi =
07 · İki bağlantı birlikte, ses ve telefon =
08 · Yalnız BLE, arka plan 60 sn, görüşme sonrası müzik =
09 · Wi-Fi’ye dönüş süresi =
10 · Uyku, uyanış ve telefon otomatik bağlantısı =
11 · Doluluk, priz tipi, şarj gücü ve saat =
Kesinti olduysa saat, süre, o anda açık ekran ve düzelme şekli =
12 · Normal gösterge geri geldi mi =
```

## 13 · Sorun olursa

**Günlükler yeterli mi?** İlk ayrım için evet. Pi, bağlantı kaynağını ve ek sorgu koşullarını gösterir. Beş saniyelik `writes_ok` doğrulanmış BLE yazmalarını, `reads` yanıt okuma başlangıçlarını sayar. Bir okumanın AAOS tarafından çözüldüğünü ekran fotoğrafıyla doğrula. `mtu=0` o aralıkta boyutun raporlanmadığı anlamına gelebilir. Build 36’da ayrı BLE olay geçmişi yok. Telefonun otomatik bağlanması, müzik veya çağrıdaki kesinti Pi’den kesin olarak gözlenemez. Bu yüzden olay saati ve deneyim notun önemli.

- **Wi-Fi bağlı, veri yok** — 01’den güncel IPv4’ü kontrol et. Telefon bazı istemcilerin birbirine ulaşmasını engelliyor olabilir. Termius’un Pi’ye erişmesi AAOS’un da erişebildiğini kanıtlamaz. Ad ve konum izinleriyle sorun varsa ağ adını geçici boş bırakıp yalnızca Pi IP’siyle sistemin seçtiği Wi-Fi üzerinden dene. Hedefli testi yapmak için sonra ağ adını geri gir. TCP yine olmuyorsa kayıt al ve 08’deki BLE moduyla devam et.
- **BLE bağlanmıyor** — Yakındaki cihazlar iznini ve `BLE battery service advertising` satırını kontrol et. Yanlış kod başka servis kimliği üretebildiğinden sürekli “Pi aranıyor” görülebilir. Pi kodunu özel ekranda yeniden karşılaştır. `challenges=0` ise Pi’ye GATT isteği ulaşmamış olabilir. `rejected>0` veya paket boyutu uyarısını not et. Pi ile araç arasında en az 247 bayt MTU beklenir. Telefonun eşleştirmesini değiştirme.
- **OBD kartları boş** — `missing` içinde `aaos_fresh` güncel AAOS verisi, `park_gear` P onayı, `zero_speed` hareketsizlik, `awake` uyanık araç veya takılı şarj, `current_ok` taze 4802 yanıtı gerektiğini gösterir. Bir engel varsa zorla sorgu gönderme. `NO FRESH TEST SAMPLE` durumunda alttaki servis kontrolünü yap. Bazı DID’lerin yanıtsız kalması normal olabilir.
- **Saat değişirse** — Pi araçtan saat eşitleyebilir. Fotoğraflardaki saatle birlikte adım numarasını yaz. Aynı açılıştaki kayıtları `mono_ms` ile sıralayabiliriz.

**Servis kontrolü** — Aşağıdaki çıktıdan yalnız durumları ve hata satırlarını paylaş. Gerekirse kullanıcı, adres veya cihaz kimliklerini gizle.

```sh
systemctl show driver-display -p ActiveState -p SubState -p WorkingDirectory -p NRestarts
systemctl is-active bluetooth rfcomm-bind
ss -ltn 'sport = :7878'
sudo journalctl -b -u driver-display -n 160 --no-pager -o short-monotonic | grep -Ei 'BLE battery|TEST35_BLE|BLE disabled|Modern display|polling started|standby|ELM327 init|Traceback|Error|failed' | tail -25
```

Kurulum tamamlandıysa hata anını ayrıca işaretle.

```sh
~/ex30-35/pi35 snap fail
~/ex30-35/pi35 pack
```

**Çevrimdışı yedek** — Pi şu anda kendi erişim noktasını yayıyor ve GitHub’a erişemiyorsa önceden telefona indirilmiş **EX30-Pi-35-Test.zip** dosyasını kullanabilirsin. Önce mevcut SSH bağlantısının çalıştığını doğrula. Termius SFTP ile ZIP’i ana dizine bu adla yükle. Yalnız `~/ex30-35` henüz yoksa aşağıdaki kutuyu kullan. Normal Git kurulumunda gerekmez.

```sh
test ! -e "$HOME/ex30-35" && python3 -m zipfile -e "$HOME/EX30-Pi-35-Test.zip" "$HOME/ex30-35" && chmod +x "$HOME/ex30-35/pi35" && "$HOME/ex30-35/pi35" check
```

Bu arşivde BLE bağımlılıkları yoktur. İnternetsiz ilk turda 04’teki `wifi` seçeneğini kullan. AAOS ve telefon, bu alternatifte Pi’nin kendi güvenilir Wi-Fi ağına katılır. Pi’nin 01’de gördüğün AP adresini ve kendi ağ adını kullan. Erişim noktası telefona aitken yapılan testten ayrı raporla. Tek telefonla Pi’ye hiç SSH erişimi yoksa yerel ağ ayarlarını uzaktan değiştirmeye çalışma. Önce kullanılabilir bir SSH yolu gerekiyor.

**Tekrar deneme** — Aynı test dizinini kullanabilirsin. Normal servise döndükten sonra Git ile kurduysan güncel sürümü aşağıdaki kutuyla al. Çevrimdışı ZIP kurulumunda Git adımını atla.

```sh
git -C "$HOME/ex30-35" pull --ff-only && "$HOME/ex30-35/pi35" check
```
