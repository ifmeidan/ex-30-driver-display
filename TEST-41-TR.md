# EX30 Companion 1.0.19 (41) · İç test

**Mevcut test kurulumunu güncelleme** · Komutlar ayrı `~/ex30-35` dizininde çalışan `pi35` kurulumu için. İlk kurulumda [genel rehberi](SETUP.md) kullan. Aracı park ettikten sonra çalıştır. Sürüş sırasında ekranla veya terminalle işlem yapma.

## 1 · Yolculuğu koru

Güncellemeden önce P’de mevcut dönemi ve mesafeyi kaydet. Bu komutlar test dizininin yolculuk dosyasını yedekler. Ana kurulumun ayrı yolculuk dosyasına dokunmaz.

```bash
cd "$HOME/ex30-35" &&
./pi35 snap before &&
./pi35 periods &&
./pi35 pack &&
cp -p ex30-companion-runner/state/trip.json "$HOME/trip-backup-$(date +%s).json"
```

Yedekleme başarısız olursa devam etmeden önce test dizinini kontrol et. Arşiv ve yedek sende kalsın. BLE kodunu veya ham kayıtları herkese açık bir yere yükleme.

## 2 · AAOS’u yerinde güncelle

İmzalı `EX30-Companion-1.0.19-41.aab` dosyasını Play Console’da **Internal testing** kanalına yükle. Araçta mevcut uygulamayı kaldırmadan aynı test hesabıyla Play Store’dan güncelle. Uygulama bilgilerinde 1.0.19’u doğrula. Ağ profilini, BLE kodunu ve uygulama verisini koru.

**Ekranı ayarla** bölümünde önceki tüketim ve mesafe tercihlerinin kaldığını kontrol et. Ana şarj kaynağı seçimi ve tanılama ekranı kalktı. Artık şarj yüzdesi AAOS’tan gelir. **Batarya** ve **Ekranı ayarla** üst menüdedir. Eski araç şablonlarında ayarlar dişli simgesiyle görünebilir.

## 3 · Pi için bir kaynak seç

**Çevrimdışı** · Termius SFTP ile `EX30-Pi-41.bundle` dosyasını Pi kullanıcısının ana dizinine kopyala. Mevcut telefon ağı ve BLE bağlantısıyla devam edebilirsin.

```bash
cd "$HOME/ex30-35" &&
git bundle verify "$HOME/EX30-Pi-41.bundle" &&
git fetch "$HOME/EX30-Pi-41.bundle" refs/heads/feat/aaos-battery-lab-ble
```

**İnternet varsa** · Paket yerine aynı dalı GitHub’dan alabilirsin.

```bash
cd "$HOME/ex30-35" &&
git fetch origin feat/aaos-battery-lab-ble
```

Seçtiğin komut hata verirse dur. Sonraki adımı aynı dizinde, arada başka bir `fetch` yapmadan çalıştır.

## 4 · Göstergeyi güncelle

```bash
cd "$HOME/ex30-35" &&
git status -sb &&
test "$(git branch --show-current)" = feat/aaos-battery-lab-ble &&
git diff --quiet && git diff --cached --quiet &&
git merge-base --is-ancestor HEAD FETCH_HEAD &&
git merge --ff-only FETCH_HEAD &&
git log -1 --oneline &&
./pi35 check &&
if [ "$(systemctl show driver-display.service -p WorkingDirectory --value)" = "$PWD/ex30-companion-runner" ]; then
  sudo systemctl restart driver-display.service
else
  ./pi35 prep && ./pi35 start
fi
```

Hata veya farklı bir dal görürsen dosyaları sıfırlama. Servis yeniden başlayınca **This session** sıfırlanabilir. **Since last charge** mevcut dönemi sürdürmeli. Test geçici bir systemd ayarı kullanır. Pi tamamen yeniden başlarsa asıl kurulum geri gelir. Teste dönmek için parkta `cd ~/ex30-35 && ./pi35 start` çalıştır.

## 5 · Parkta doğrula

```bash
sleep 25
cd "$HOME/ex30-35" &&
./pi35 snap after &&
./pi35 periods &&
./pi35 reconnect
```

- `test_active=True`, güncel AAOS ve OBD değerleri ile önceki `period_id` ve mesafeyi kontrol et. İlk bağlantı henüz kurulmadıysa bir süre sonra `./pi35 snap live` ile tekrar bak.
- Ana yüzde araçla aynı olmalı. Sadece bir ortalama görünmeli. BMS seçili ve dönem tam ise `consumption_active=bms`, `bms_nominal_wh` ise bu dönemde araçtan okunan ilk nominal değer olmalı. BMS veya kapasite eksikse AAOS’a geçiş ya da boş değer beklenir.
- `source=ble` ve `tcp=False` ile araç verisi akabilir. Harita yönlendirmesi Wi-Fi gerektirir. İkisi de açıkken parkta Wi-Fi kesilip döndüğünde güncel BLE ile veri akışını ve TCP’nin geri gelişini kontrol et. Yeni bağlantı onayı kendiliğinden açılmamalı.

## 6 · Birkaç günlük deneme

Normal kullanımda uyku ve uyanmayı, telefon sesini ve hassas mesafeyi kontrol et. Sonraki şarjda araç ile Pi’nin kalan sürelerini aynı anda karşılaştır. Kablo çıkarılınca tek yeni şarj dönemi beklenir. Şarj eğrisinin yatay ekseninde BMS, ana göstergede AAOS kullanılır.

Sürüşten sonra P’de aracı ve Pi’yi mümkün olduğunca aynı anda kaydet. Parkta enerji tüketimi devam edebildiği için bekleme süresini de not al.

```bash
cd "$HOME/ex30-35" &&
./pi35 snap end &&
./pi35 periods &&
./pi35 reconnect &&
./pi35 pack
```

Asıl Pi kurulumuna dönmek istersen parkta `~/ex30-35/pi35 restore` çalıştır. Bu işlem iki kurulumun yolculuk geçmişlerini birleştirmez. İç test sonuçlarını değerlendirdikten sonra aynı paketi kapalı teste aktarabilirsin.

[Ölçümler, eski sürüm sınırları ve inceleme listesi](ex30-companion-aaos/docs/release-41.md)
