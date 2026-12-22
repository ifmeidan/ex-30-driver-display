# EX30 Companion · Internal 35

Bu dal AAOS 1.0.14-internal.1 ve eşleşen Raspberry Pi yazılımını içerir. Build 34’teki Wi-Fi tanılama ve hedefli yeniden bağlanma açıktır. Bluetooth LE ilk kurulumda kapalıdır. Sürüş göstergesi ve mevcut OBD güç hesabı korunur.

## Önce AAOS

1. Play Internal Testing için imzalı `.aab` paketini kullanın. Uygulamanın paket adı `com.ex30companion`, sürüm kodu `35`.
2. Parkta **Batarya → Canlı** ekranında AAOS’un sağladığı şarj, enerji, kapasite ve AC akım sınırı gibi verileri kontrol edin. Pi bağlanmadan da yerel alanlar çalışır. Eksik ölçümler çizgiyle gösterilir.
3. **Demo** yalnızca ekranda örnek değerler gösterir. Bu değerler Pi’ye gönderilmez. Ekrandan çıkınca demo kapanır.
4. **Ekranı ayarla → Wi-Fi tanılama** ekranında derleme numarasını ve uyanış kayıtlarını kontrol edin. Kayıtların en yenisi üsttedir. Kayıtlı Pi ağına yeniden bağlanmayı sınarken **Yalnızca BLE kullan** kapalı olmalı. Sadece adres girilirse uygulama mevcut ağı kullanır. Hedefli yeniden bağlanma için Pi ağ adı, gerekli izinler ve kayıtlı ağ profili gerekir. [Zamanlama ve izinler](ex30-companion-aaos/docs/permissions.md)

## Pi tarafı

Aynı daldaki `ex30-companion-runner` sürümünü kullanın. Mevcut ekran servisini çalıştıran kullanıcıyla bu dizinde, Bluetooth için bir kez çalıştırın.

```sh
venv/bin/python -m pip install -r requirements-ble.txt
venv/bin/python -m aaos_bridge.ble_server --init "$HOME/.config/ex30/companion.key"
```

32 karakterli kodu gizli tutun. Servis günlüklerine veya Git’e koymayın. `driver-display` servisindeki mevcut `scripts/launch.sh` çağrısına gerekli seçenekleri ekleyin. Varsa `--aaos-nav` gibi önceki seçenekleri koruyun. İkinci bir okuyucu başlatmayın.

| Deneme | Eklenecek seçenekler |
| --- | --- |
| Wi-Fi üzerinden OBD dönüşü ve normal Pi göstergesi | `--battery-lab` |
| Pi’de park ekranı | `--battery-lab --battery-screen live` |
| Pi’de karşılaştırma ve Bluetooth desteği | `--battery-lab --battery-screen test --ble-key /home/KULLANICI/.config/ex30/companion.key` |

Anahtar yolunu gerçek kullanıcıya göre değiştirin. `journalctl -u driver-display -f` çıktısında `BLE battery service advertising` satırını arayın. Pi ekranına dokunarak veya B tuşuyla normal göstergeye dönülebilir. [BlueZ gereksinimleri ve protokol](ex30-companion-runner/docs/battery_ble.md)

## Telefon bağlıyken ilk deneme

1. Parkta önce telefonun kendiliğinden bağlanmasını bekleyin. Müzik ve görüşme sesini kontrol edin.
2. **Batarya → Bluetooth** altında Pi kodunu girin. **Bağlan** ile yakındaki cihazlar iznini verin. Sistemin telefon eşleştirmesini değiştirmeyin. İlk testte Wi-Fi açık kalsın.
3. **Bağlı · çift yönlü veri** durumunu ve OBD kaynağında BLE etiketini kontrol edin. Uygulamadan çıkıp müzik ve görüşme sesini yeniden deneyin. Uyku ve uyanıştan sonra telefonun ve Pi’nin durumunu karşılaştırın.
4. **Yalnızca BLE kullan** seçilirse Companion’ın Wi-Fi ve Haritalar aktarımı duraklar. BLE, ekran verilerini düşük sıklıkta taşır. Normal sürüş ve navigasyon için Wi-Fi’yi açık bırakın.
5. Telefon bağlantısı veya ses etkilenirse **Bluetooth → Kapat ve unut** ile Companion BLE’yi kapatın. Wi-Fi profili korunur. Pi’de eski davranışa dönmek için eklenen test seçeneklerini kaldırın.

BLE oturumu şifrelidir. Mevcut Wi-Fi aktarımı yerel TCP kullanır. Wi-Fi testini yalnızca güvenilir Pi ağında yapın. Pi aynı adaptör üzerinden hem mevcut OBD seri bağlantısını hem de BLE yayınını desteklemelidir. Gerçek EX30, telefon ve Pi ile eşzamanlı çalışma henüz doğrulanmadı.

## Ölçüm planı

Ek OBD sorguları güncel AAOS verisi, P, sıfır hız ve yanıt veren adaptör gerektirir. Bunlar sabit bir salt okunur listeden, saniyede en çok iki ek sorguyla çalışır. Araç hareket ettiğinde park görünümü kapanır. **Test** sayfasında iki farklı şarj yüzdesinde, parkta ve mümkünse şarj sırasında aşağıdaki değerleri kaydedin.

| Alan | Kontrol |
| --- | --- |
| `4801` | İki baytlık yanıtı 500’e bölün. Aday BMS yüzdesinin AAOS doluluğuyla nasıl değiştiğini izleyin. |
| `4802`, `4803` | Aday akım `(ham − 16384) / 10` A, aday gerilim `ham / 100` V. Yakın zamanlı ölçümlerle bulunan kW değerini AAOS ile karşılaştırın. Eksi şarj, artı tüketim yönüdür. |
| `4907`, `4908`, `4804` | Yüksek ve düşük hücrelerin kimliklerini, mV farkını ve soğutma sıvısı sıcaklığını bağımsız ölçümlerle kontrol edin. |
| `496D`, `4945`, `491B`, `ATRV` | SoH, en sıcak sensör, ortalama sıcaklık ve adaptör beslemesini doğrulayın. SoH doğrudan OBD yanıtından gelir. |
| Motor ve modül yanıtları | Birimler doğrulanana dek ham DID baytlarını inceleyin. |

`logs/battery_lab.jsonl` ve önceki `.1` dosyasında ham yanıtlar, örnek yaşları ve AAOS karşılaştırmaları bulunur. Her dosya en fazla 2 MiB tutar. `--no-drive-log` bu kaydı da kapatır. Gerçek araçta doğrulanana kadar aday değerleri ana göstergeye veya enerji hesabına taşımayın.
