# EX30 Companion 1.0.17 (39) · İç test

Bu paketi önce Internal testing kanalında dene. Pi dalı `feat/aaos-battery-lab-ble`. 38 ile çapraz bağlantı desteklenir. Yeni mesafe ve şarj mantığının tamamını denemek için iki ucu da güncelle. Bu denemede telemetri geçmişi ve grafikler kapsam dışında.

## 1 · Araçta başlamadan

Araç P’deyken kurulum yap. Mevcut `ex30-pi` kaydını silme. Önceki testin sonunda asıl gösterge geri yüklenmişti. Pi’nin internete erişimi varken Termius’ta aşağıdaki bloğu kullan. Deneme dizininde yerel değişiklik varsa önce kontrol et.

```bash
git -C "$HOME/ex30-35" status -sb
git -C "$HOME/ex30-35" pull --ff-only origin feat/aaos-battery-lab-ble &&
git -C "$HOME/ex30-35" log -1 --oneline &&
~/ex30-35/pi35 check &&
~/ex30-35/pi35 prep &&
~/ex30-35/pi35 start
```

İnternet yoksa paketteki `EX30-Pi-39.bundle` dosyasını SFTP ile ana dizine kopyala. İlk bloktaki pull yerine şunları kullan. `prep` bağımlılıkları daha önce kurulduysa çevrimdışı çalışır.

```bash
cd ~/ex30-35 &&
git bundle verify "$HOME/EX30-Pi-39.bundle" &&
git pull --ff-only "$HOME/EX30-Pi-39.bundle" feat/aaos-battery-lab-ble &&
./pi35 check && ./pi35 prep && ./pi35 start
```

`DASHBOARD ACTIVE BLE enabled` ve `test_active=True` beklenir. Anahtar zaten eşliyse tekrar girme. Gerekirse yalnız özel terminalde `~/ex30-35/pi35 key` çalıştır. Ekran görüntüsü alma. Pi telefon ağına bağlıysa ve mevcut AP profili `ex30-pi-ap` ise Wi-Fi testinden önce aşağıdaki komutla AP’ye dön. SSH oturumu kesilir. Telefonu Pi ağına geçirip 192.168.4.1 üzerinden tekrar bağlan.

```bash
sudo systemd-run --on-active=5s /usr/bin/nmcli connection up id ex30-pi-ap ifname wlan0
```

## 2 · Öncelikli park testleri

Başlangıçta **Araç ve batarya verileri → İkisi de**, navigasyon kapalı, ana şarj **Araç (AAOS)**, ortalama **Batarya (BMS)**, mesafe **Kilometre sayacı** seç. Ayarlardaki seçili düğmeler tercihi, Pi satırı fiilen kullanılan kaynağı gösterir. OBD yanıt kanalı ayrı gösterilir. Ana ekrandaki **Batarya** düğmesi parkta canlı ölçümleri açar.

| Deneme | Beklenen sonuç |
|---|---|
| Art arda 5 kez BLE → Wi-Fi → BLE | Pi’de P, hız ve menzil kaybolmaz. Navigasyon paneli yanlışlıkla açılmaz. İlk geçerli TCP ölçümü gelene kadar taze BLE korunur. İki bağlantı da yoksa son BLE verisi 3 sn sonra eskir. |
| Pi hazır, araç yeniden açılıyor | Uyanıştan sonra iki dakika uygulamayı açma. Wi-Fi ve BLE ilk veri sürelerini ayrı kaydet. BLE telefonun sesini yönetmez. |
| Pi geç geliyor veya başka ağ seçilmiş | En az 130 sn bekle. Uygulama seçim penceresi açmaz. Tanılamada +30, +75, +120 sn tarama taleplerini veya sistemin kısıtlamasını gör. Tarama sonucunda ağ görülse de Android katılmayabilir. Hazır rota için yeni tarama beklenmez. |
| Pi uygulaması kapalı, ağ açık | TCP yeniden denenir. Wi-Fi seçimi istenmez. BLE’nin de aynı Pi hizmetine bağlı olduğunu hesaba kat. |
| Elle ağ seçimi | **Profili kaydet** uygulamadaki ayarı saklar. **Aracın ağlarına ekle** sistem kaydı ister. **Şimdi bağlan** parkta tek bir hedefli istek gönderir. Bir kez iptal et ve sonraki taramada kendiliğinden tekrarlanmadığını kontrol et. Geçici bağlantı ve kayıtlı profil aynı adla ayrı görünebilir. |
| Yalnız BLE, sonra Haritalar açık | Navigasyon kapalıyken telemetri BLE’den gelir ve Companion Wi-Fi talebini bırakır. İzinli Haritalar paylaşımında TCP yalnız navigasyonu taşır. `tcp=True`, `source=ble` ve `Wi-Fi navigation only` birlikte normaldir. |
| Bağlantı kaybı | Pi hazır ve geç açılma denemelerini mümkünse üçer kez yap. Ses kesintisi, müdahale, istemsiz pencere, eksik ölçüm ve yeniden bağlanma süresini ayrı yaz. |

Her denemeden önce ve sonra ilgili komutu kullan. Telefonun bağlantısı kesilirse SSH’ye geri dönünce `reconnect` önceki olayları okur.

```bash
~/ex30-35/pi35 snap before
~/ex30-35/pi35 snap after
~/ex30-35/pi35 reconnect
```

**Wi-Fi ve BLE tanılama** başlığındaki süreler AAOS köprüsü uyandığında başlar. TCP süresi selamın gönderilmesine, BLE süresi doğrulanmış çift yönlü veriye kadardır. İlk araç ölçümü ayrıca yazılır. Pi’deki BLE kayıtları yaklaşık 5 saniyelik pencerelerdir. `stale` bir süre aşımıdır. Uyanış veya gerçek kopuş anını vermez.

## 3 · Sonraki sürüş ve şarj

1. P’de **Hassas mesafe** seç. **Wi-Fi ve BLE tanılama → Mesafe kontrolü → Başlat** isteğe bağlıdır. 18.000 ham hız örneği ve zamanları AAOS belleğinde kalır. Sürüşten sonra aynı yerden örnek sayısını, mesafeyi ve boşlukları oku. **Durdur ve sil** ya da uygulama işleminin sonlanması bunları siler. Kontrolü açmasan da hassas mesafe hesabı çalışır.
2. Yola çıkmadan `~/ex30-35/pi35 snap before` çalıştır. Sürüş boyunca ekrana veya terminale müdahale etme. Park ettikten sonra `~/ex30-35/pi35 snap after` kullan. 10 km’lik kalibrasyon penceresini görebilmek için mümkünse 12 km’den uzun bir sürüş seç.
3. `distance_active`, `odo_km`, `precise_km`, `distance_delta_km`, `distance_coverage_pct`, `distance_fill_km`, `distance_scale` ve `distance_reason` alanlarına bak. Ham hız `PERF_VEHICLE_SPEED` ve araç zamanıyla hesaplanır. Gösterge hızı yalnız kadrana gider. 2 sn’den uzun hız boşlukları uzatılmaz. Pi iki kanaldaki aynı sayacı bir kez işler. 10 km pencere, %25 düzeltme ve 1,5 km sapma eşiği ilk sürüşte doğrulanacak değerlerdir.
4. BMS net enerjisi, şarj sonrası başlangıç yüzdesi ile son yüzde arasındaki düşüşün dönem başındaki ilk geçerli `INFO_EV_BATTERY_CAPACITY` (Wh) ile çarpılıp 100.000’e bölünmesidir. Örneğin %80 → %77 ve 66.000 Wh, 1,98 kWh verir. 10 km’de 19,8 kWh/100 km çıkar. Bu bir tahmindir. Gerilim ve akım anlık gücü gösterir. AAOS hesabı kalan Wh farkını kullanır. Bir kilometre altında ortalama bekler. Kapasite yoksa BMS kWh üretilmez. Geç başlayan BMS aralığı kısmi işaretlenir.
5. Bir sonraki şarjda kablo takılı bekleme, güç girişi, ara verme ve tamamlanma anlarında `~/ex30-35/pi35 snap charge` kullan. `charge_state` alanı gelmeyebilir. Pi fiş, güç ve doluluk değişimiyle de kanıt arar. `charge_phase`, `charge_evidence`, `period_id`, `period_reason`, `bms_partial` ve `uncertain` alanlarını kaydet. Sadece fiş takmak dönemi sıfırlamamalı.
6. Şarj olmadan kapanıp açılan Pi’de aynı dizindeki `state/trip.json` başlangıcı korunur. Böylece bekleme kaybı ve gidilen DD01 mesafesi hesaba katılır. Pi kapalıyken arada yapılmış her şarj iki ölçümden anlaşılamaz. Belirsiz veya farklı başlangıçlı dönemleri doğrulama kıyasına katma.

## 4 · Kaydet ve geri dön

```bash
~/ex30-35/pi35 snap end
~/ex30-35/pi35 reconnect
~/ex30-35/pi35 pack
~/ex30-35/pi35 restore
systemctl show driver-display --no-pager -p ActiveState -p WorkingDirectory
```

`restore` geçici göstergeyi kaldırır. Önceki çalışma dizini ve `active` beklenir. Wi-Fi profilini, BlueZ’yi veya AAOS ayarlarını değiştirmez. Eski Pi’ye dönerken uygulamada **Wi-Fi**, iki kaynakta **Araç (AAOS)** ve **Kilometre sayacı** seç. Haritalar önceki tercihe göre açık kalabilir.

`pi35 pack` zaman, sayaç, hız, şarj ve batarya verileri içerir. ZIP’i özel tut. Paylaşmadan önce içeriği kontrol et. Asıl uygulamanın ham kayıtları veya parola ve eşleme anahtarı bu paket için gerekmez. Geçici test dizinindeki sayısal kayıtların tutulmasına `restore` ile son verilir. Saklamak istemediğin ZIP’i ve test dizinindeki `logs/battery_lab.jsonl` ile `.1` kopyasını silebilirsin.

Son paketin ölçümlerini çevrimdışı karşılaştırmak için aşağıdaki komutu kullan. Çalışan göstergeye dokunmaz. En yeni test aralığını boş geçici durumla başlatır. Örnekleri, ortada kapanıp yeniden açılma ve yaklaşık %10 gözlem kaybı eklenmiş bir kopyayla karşılaştırır. Kaydedilmeyen ara olayları yeniden üretemez.

```bash
cd ~/ex30-35/ex30-companion-runner
python3 -m ui.trip_replay "$(ls -t "$HOME"/ex30-35-*.zip | head -1)"
```
