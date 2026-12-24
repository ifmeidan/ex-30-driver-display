# EX30 Companion 1.0.18 (40) · Şarj sonrası araç testi

**Kısa tur** Önce 1. adımı uygula. Pi için 2 veya 3’ten birini seç. Ardından 4–6 ile park kontrolünü ve sürüşü tamamla. 7–8 ayrı denemeler. 9. adım asıl göstergeye döner.

## 1 · Şarjın sonunu kaydet ve AAOS’u güncelle

Araç P’deyken, mümkünse kabloyu çıkarmadan ve uygulamayı güncellemeden önce Termius’ta çalıştır. Pi test servisi kapanmışsa eski satırları güncel kabul etme.

```bash
~/ex30-35/pi35 snap charge
~/ex30-35/pi35 pack
```

Şarj devam ediyorsa aynı dakika içinde Volvo’nun tahminini ve Pi ekranını kaydet. Hedefte süre kaybolabilir. Şarj tamamlandıysa süre ve eğri kontrolünü bir sonraki şarja bırak. Yalnızca test için şarjı yeniden başlatmaya gerek yok.

**AAOS** İmzalı `EX30-Companion-1.0.18-40.aab` paketini Play Console’da Internal testing kanalına yükle. Araçtaki Play Store’dan güncelle. Tanılamada **Derleme 40** yazısını doğrula. Kayıtlı ağı, BLE kodunu ve uygulama verisini koru. Yeni üst menüden Batarya ve Ekranı ayarla’ya gir. Eski araç şablonlarında ayarlar dişli simgesiyle görünebilir.

**Pi** Mevcut test dizinini kullan. Yeni sürüme geçmek için aşağıdaki iki yöntemden birini seç. Önce güncellemeyi doğruluyoruz, ardından geçici servis ayarını kaldırıp aynı dizinden yeniden başlatıyoruz. `restore` mevcut testin yolculuk dosyasını silmez. Pi yeniden açılmışsa `No test override` beklenebilir.

## 2 · Pi internete bağlıysa

```bash
cd "$HOME/ex30-35" &&
git status -sb &&
test "$(git branch --show-current)" = feat/aaos-battery-lab-ble &&
git diff --quiet && git diff --cached --quiet &&
git fetch origin feat/aaos-battery-lab-ble &&
git merge-base --is-ancestor HEAD FETCH_HEAD &&
./pi35 restore &&
git merge --ff-only FETCH_HEAD &&
git log -1 --oneline &&
./pi35 check && ./pi35 prep && ./pi35 start
```

Yerel değişiklik, beklenmedik dal veya hata varsa dur. Dosyaları sıfırlama. Komut sonunda `DASHBOARD ACTIVE BLE enabled` ve `test_active= True` beklenir. Ardından 4. adıma geç.

## 3 · Pi internete bağlı değilse

Termius SFTP ile `EX30-Pi-40.bundle` dosyasını Pi kullanıcısının ana dizinine kopyala. Önceki testin bağımlılıkları ve Bluetooth anahtarı korunur. Paket tüm dal geçmişini içerir.

```bash
cd "$HOME/ex30-35" &&
git status -sb &&
test "$(git branch --show-current)" = feat/aaos-battery-lab-ble &&
git diff --quiet && git diff --cached --quiet &&
git bundle verify "$HOME/EX30-Pi-40.bundle" &&
git fetch "$HOME/EX30-Pi-40.bundle" feat/aaos-battery-lab-ble &&
git merge-base --is-ancestor HEAD FETCH_HEAD &&
./pi35 restore &&
git merge --ff-only FETCH_HEAD &&
git log -1 --oneline &&
./pi35 check && ./pi35 prep && ./pi35 start
```

Hata varsa dur. `DASHBOARD ACTIVE BLE enabled` ve `test_active= True` beklenir. Kimlik doğrulama kodunu paylaşma.

## 4 · Şarj dönemini ve iki bağlantıyı doğrula

Pi halen telefon ağına bağlıysa ve Wi-Fi testi için `ex30-pi-ap` profiline dönmen gerekiyorsa yalnızca o zaman bu komutu çalıştır. SSH kopar. Telefonu `ex30-pi` ağına geçirip `192.168.4.1` üzerinden yeniden bağlan.

```bash
sudo systemd-run --on-active=5s /usr/bin/nmcli connection up id ex30-pi-ap ifname wlan0
```

Companion’da **İkisi de**, ana gösterge **Araç (AAOS)**, ortalama **Batarya (BMS)** ve **Hassas mesafe** seç. İlk bağlantıda her iki kanalı bekle. Ana ekranda BLE ile Wi-Fi durumları yan yana görünmeli. Batarya ekranında OBD değerleri yenilenmeli.

Kablo hâlâ takılıysa 40 ile `~/ex30-35/pi35 snap charge` al. Şarjın sonunda kabloyu çıkar. Kablo zaten çıkmışsa tekrar takma. Harekete geçmeden P’de en az 15 saniye bekle.

```bash
sleep 15
~/ex30-35/pi35 snap after
~/ex30-35/pi35 periods
```

- `parked=True`, `missing=[]`, `charge_phase=unplugged` ve yeni OBD okumalarını kontrol et. Aynı şarj ikinci bir dönem oluşturmamalı. Testin mevcut dönem kimliğini 1. adımla karşılaştır.
- `periods` asıl ve test dizinlerinin diskteki başlangıç değerlerini salt okunur gösterir. İki kaydın kimlikleri bağımsızdır. Dosyaları birbiriyle değiştirme.
- Tam BMS başlangıcında `bms_partial=False`, `consumption_active=bms` ve geçerli `bms_nominal_wh` beklenir. Geç başlayan BMS için aynı dönemin tam AAOS ölçümü varsa o kullanılır. İkisi de eksikse ortalama boş kalır. Eksik dönemi tüketim doğrulamasına katma.

## 5 · Parkta Wi-Fi kaybını dene

P’de iki bağlantı da canlıyken aşağıdaki kaydı al. `source=tcp` olduğunu ve son iki BLE raporunda hem `writes_ok` hem de `reads` değerlerinin sıfırdan büyük olduğunu doğrula. Bu sayaçlar yaklaşık beş saniyede bir sıfırlanır. Yalnızca soketin açık olması yeterli değil.

```bash
~/ex30-35/pi35 snap mixed
```

**Yalnız araç Wi-Fi’sini kapat.** Pi ağını ve BLE’yi açık tut. 3–5 saniye sonra çalıştır.

```bash
~/ex30-35/pi35 snap lost
```

Güncel BLE ile `source=ble`, ilerleyen `seq` ve sabit `period_id` beklenir. Pi’de `tcp=True` bir süre kalabilir. Trip paneli kaybolmamalı. Wi-Fi’yi yeniden aç ve otomatik bağlantıyı bekle. “Şimdi bağlan”a dokunma. Bağlantı kurulduğunda çalıştır.

```bash
~/ex30-35/pi35 snap rejoin
~/ex30-35/pi35 reconnect
~/ex30-35/pi35 pack
```

`TCP -> BLE` ve `BLE -> TCP` satırlarında ölçümlerin yaşlarını karşılaştır. Normalde hazır BLE, TCP soketi kapanınca hemen devralır. Soket açıkken veri durursa 0,5 sn eşik, 0,2 sn kontrol aralığı ve bir sonraki geçerli BLE örneğinin zamanı etkilidir. Bunlar ekranda garanti edilen süreler değildir. İki akışta da yeni hız yoksa 3 sn sonra çizgi beklenir. Veri dönmezse veya hız/vites hatalı görünürse sürüş testini ertele ve 9. adıma geç.

## 6 · Sürüşü kaydet

**66 ve 69 kWh karşılaştırması.** `pi35` testinde ortalama tüketimi BMS olarak seç. Geçerli BMS ölçümü ve eksiksiz dönem başlangıcı varsa P ekranı her iki kapasite için net enerjiyi ve ortalamayı gösterir. Alt şeritte iki ortalama en az 1 km sonra yan yana görünür. İkisi de son şarjdan itibaren aynı BMS yüzde puan farkını ve mesafeyi kullanır. Araçtan gelen nominal kapasite, menzil ve kaydedilmiş dönem değişmez. AAOS yedeği aktifken karşılaştırma gizlenir.

İlk ve son `snap` kayıtlarında `bms_66_net_kwh`, `bms_69_net_kwh`, `bms_66_kwh_per_100km` ve `bms_69_kwh_per_100km` alanlarını karşılaştır. Sadece yeni yol bölümünü ölçmek için aynı dönemin iki durağındaki net enerji farkını mesafe farkına böl ve 100 ile çarp. Parkta harcanan enerji de iki kayıt arasındaki farka girer.

P’de `SINCE LAST CHARGE` başlığını ve başlangıç mesafesini kontrol et. İstersen **Wi-Fi ve BLE tanılama → Mesafe kontrolü → Başlat** ile AAOS’ta en fazla 18.000 örneği geçici olarak kaydet. Kalibrasyonu görmek için mümkünse 12 km veya daha uzun bir rota seç. Kısa sürüş de mesafeyi sınar. İlk 1 km’de ortalama boş kalabilir.

```bash
~/ex30-35/pi35 snap before
```

**Sürüş boyunca ayar, telefon veya terminal kullanma.** Normal şekilde sür. Park edip P’ye geçince aynı mesafe kontrolünü aç. Sonuçları aldıktan sonra istersen Durdur ve sil’i kullan.

```bash
~/ex30-35/pi35 snap after
~/ex30-35/pi35 reconnect
~/ex30-35/pi35 pack
```

Karşılaştırma için iki `snap` çıktısını, Pi özeti ile AAOS Mesafe kontrolü fotoğraflarını ve son ZIP’in adını sakla. ZIP zaman, hız, sayaç ve batarya bilgileri içerir. Özel tut.

- Mesafede `precise_km`, `odo_km`, `distance_coverage_pct`, `distance_gaps`, `distance_scale` ve `distance_fill_km` alanlarını kontrol et. Hassas sayaç ham `PERF_VEHICLE_SPEED` ve araç zamanını kullanır. Kadran hızı mesafeye girmez.
- Enerjide `period_id`, `bms_delta_pct`, `bms_nominal_wh`, `bms_net_kwh`, `bms_kwh_per_100km`, `aaos_net_kwh` ve `uncertain` alanlarına bak. BMS hesabı dönem başındaki AAOS INFO kapasitesini kullanır. 66.000 Wh ve 3 yüzde puan düşüş 1,98 kWh eder. 10 km’de ortalama 19,8 kWh/100 km olur.

## 7 · Sonraki park ve şarj kontrolleri

- Wi-Fi hazır değilken tanılamada uyanıştan veya Wi-Fi kaybından itibaren 20, 30, 60, 120 ve ardından her 45 saniyede tarama isteği beklenir. Android taramayı reddedebilir. Rota erken hazırsa TCP hemen başlamalı. Otomatik seçim penceresi çıkmamalı.
- P’de Wi-Fi ve BLE arasında beş kez geç. Trip başlığını, mesafeyi ve vitesi kontrol et. BLE telemetriyle Haritalar açıksa TCP yalnız navigasyon taşıyabilir.
- Pi servisi yeniden başlatma denemesinde önce `pack` al. Ardından `sudo systemctl restart driver-display.service` çalıştır. İlk BLE taramasından itibaren 180 sn boyunca sistem güç tasarrufu kapalıyken `requested BALANCED` beklenir. İlk eşleşme, GATT ve doğrulanmış veri sürelerini ayrı kaydet. Mümkünse üç tur karşılaştır.
- Bir şarj sırasında aynı anda araç ve Pi tahminlerini karşılaştır. EX30’da 126 ham birim 2 sa 6 dk, 124 birim 2 sa 4 dk olmalı. Fiş çekildiğinde tahmin silinmeli. Şarj eğrisinde yatay eksen taze BMS yüzdesi, dikey eksen AAOS gücü. Ana gösterge tercihini değiştirmek eğriyi kaydırmamalı.

## 8 · Ayrı bir soğuk açılışta Wi-Fi denemesi

**Bu adımı sürüşten önce atla.** Normal güncelleme açılış ayarlarını değiştirmez. Birkaç olağan açılışta `~/ex30-35/pi35 boot` ile ilk AP, ekran ve TCP zamanlarını kaydet. Pi’nin duvar saati AAOS verisi geldiğinde düzeltilebildiği için açılışa göre süreleri kullan.

Ayrı bir zamanda, Pi’ye yeniden erişim imkânın varken istersen aşağıdaki tek açılış denemesini etkinleştir. Mevcut otomatik `ex30-pi-ap` profilini bekler. Bir sonraki açılışta henüz bağlantı kurmamış wlan0 için AP’yi erken istemeyi dener. Telefon ağıyla aynı anda başlarsa hangi profilin seçildiği değişebilir. Bu deneme kalıcı hız kazancı vaat etmez.

```bash
sudo /usr/bin/python3 -I ~/ex30-35/ex30-companion-runner/scripts/early_pi_ap.py arm
```

Sonraki açılışta `pi35` geçici gösterge ayarı kalkar. Önce ölç ve deneme yardımcısını kaldır. Gösterge testi gerekiyorsa yeniden `~/ex30-35/pi35 start` çalıştır.

```bash
~/ex30-35/pi35 boot
sudo /usr/bin/python3 -I /usr/local/libexec/ex30-early-ap.py remove
```

## 9 · Son kaydı al ve asıl göstergeye dön

Geçici denemeyi sonlandırmak istediğinde P’de çalıştır. Servisin asıl dizinden `active` olarak döndüğünü doğrula. Asıl Pi sürümü için Companion’da Wi-Fi, ana gösterge ve ortalamada Araç (AAOS), mesafede Kilometre sayacı seç.

```bash
~/ex30-35/pi35 snap end
~/ex30-35/pi35 reconnect
~/ex30-35/pi35 pack
~/ex30-35/pi35 restore
systemctl show driver-display --no-pager -p ActiveState -p WorkingDirectory
systemctl is-active bluetooth rfcomm-bind
```

`restore` geçici göstergeyi kaldırır. AAOS sürümü, kayıtlı ağ, Bluetooth anahtarı ve isteğe bağlı erken AP denemesi ayrı kalır.
