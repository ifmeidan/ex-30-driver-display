# EX30 · 1.0.15 (37) araç testi

Komutları **Pi’ye bağlı Termius** oturumuna yapıştır. Ayar, ekran ve kayıt işlemlerini araç park halindeyken yap. Normal göstergeyi kullanacağız. Tek tanılama ekranı AAOS’taki Wi-Fi tanılama.

## Kesinti olursa

Telefonun araç bağlantısı düşerse veya müzik ya da görüşme kesilirse saati not et. Companion → Ekranı ayarla → **Wi-Fi** seç. Telefon eşleştirmesini koru. Aşağıdaki bloğu yalnızca testi sonlandırmak için kullan.

```sh
~/ex30-35/pi35 snap fail
~/ex30-35/pi35 pack
~/ex30-35/pi35 restore
```

## Sürüm ve bağlantı

Play Internal Testing üzerinden güncelle. **EX30 Companion → Ekranı ayarla → Wi-Fi tanılama** üstünde **Derleme 37** yazmalı. Telefonun araca otomatik bağlandığını kontrol et ve Bluetooth üzerinden müzik başlat.

- Pi telefonunun erişim noktasına bağlıysa Termius’ta güncel Pi adresini kullan. İlk güncellemeyi bu bağlantıyla yapabilirsin.
- Pi kendi **ex30-pi** ağını yayıyorsa telefonunla o ağa katılıp **bigpika@192.168.4.1** üzerinden bağlan. GitHub’a erişemiyorsan sonraki adımın çevrimdışı yolunu kullan. Böylece Pi ağını değiştirmen gerekmez.

```sh
whoami
ip -4 -brief addr show scope global
iw dev | grep -E 'Interface|type '
git -C "$HOME/ex30-35" status -sb
systemctl show driver-display --no-pager -p ActiveState -p WorkingDirectory
getent ahostsv4 github.com | head -1
```

Kullanıcı **bigpika**, dal **feat/aaos-battery-lab-ble** olmalı. Normal servis **ex30-git/ex30-companion-runner** dizininden çalışır. Eski deneme hâlâ etkinse önce 9. adımdaki geri dönüşü uygula.

## Pi kodunu güncelle

**Tek yol seç.** İnternet varsa ilk kutuyu kullan. Önceki testin ZIP dosyaları korunur.

```sh
git -C "$HOME/ex30-35" pull --ff-only &&
git -C "$HOME/ex30-35" log -1 --oneline
```

**Çevrimdışı alternatif** için 07f6cc4 sürümündeki Pi’ye Termius SFTP ile **EX30-Pi-37.bundle** dosyasını doğrudan ana dizine kopyala. Önceki kurulumun BLE paketleri yerinde olmalı. Bu dosya yalnızca ilgili Git değişikliklerini taşır.

```sh
git -C "$HOME/ex30-35" bundle verify "$HOME/EX30-Pi-37.bundle" &&
git -C "$HOME/ex30-35" pull --ff-only "$HOME/EX30-Pi-37.bundle" refs/heads/feat/aaos-battery-lab-ble &&
git -C "$HOME/ex30-35" log -1 --oneline
```

## Geçici göstergeyi aç

```sh
~/ex30-35/pi35 check &&
~/ex30-35/pi35 prep &&
~/ex30-35/pi35 start
```

**CHECK OK**, **PREP OK**, **DASHBOARD ACTIVE** ve **BLE battery service advertising** bekle. Başlangıçta AAOS bağlantısı henüz yoksa veriler boş olabilir. Hata varsa sonraki adıma geçmeden çıktıyı kaydet. Yardımcının adı geriye uyum için **pi35** kaldı. Kayıtlar ve yolculuk durumu bu ayrı çalışma dizinine aittir. Pi yeniden başlarsa geçici servis ayarı kalkar.

## Gerçek Pi ağı ve Wi-Fi

Pi zaten kendi ağındaysa bu adımın ilk iki komut kutusunu atla. Telefondaki erişim noktasında yapılan test farklı bir ağı ölçer. Önce Pi profilini kontrol et.

```sh
nmcli -g 802-11-wireless.mode,802-11-wireless.ssid,ipv4.addresses,connection.autoconnect connection show ex30-pi-ap
```

Sırayla **ap**, **ex30-pi**, **192.168.4.1/24**, **yes** görünüyorsa aşağıdaki komut Pi’yi kendi ağına geçirir. **Termius bağlantısı kesilecek.** Beş saniye bekle, telefon erişim noktasını kapat, telefondan ex30-pi ağına katıl ve Termius ile bigpika@192.168.4.1 adresine tekrar bağlan. Telefonun araçla Bluetooth bağlantısını değiştirme.

```sh
sudo systemd-run --on-active=5s /usr/bin/nmcli connection up id ex30-pi-ap ifname wlan0
```

Araç Wi-Fi ayarlarında **ex30-pi** için otomatik bağlantıyı aç. Companion’da **Wi-Fi** seç. Profil **ex30-pi** ve **192.168.4.1** ise koru. Farklıysa **Wi-Fi ayarları** içinden adresi, ağ adını ve WPA2 parolasını kaydet. Konum açık, uygulamanın konum erişimi her zaman ve tam olmalı. Ağ adı boşsa hedefli arama yapılmaz.

```sh
sleep 10
~/ex30-35/pi35 snap wifi
```

**tcp=True**, **source=tcp** ve güncel **OBD** bekle. Batarya ekranında Wi-Fi veri yaşı birkaç saniye içinde güncellenmeli. Bu aşamada Android sistemindeki manuel katılımı otomatik bağlantı başarısı sayma.

## Soft reboot ve seçim penceresi

Wi-Fi seçiliyken, Pi açık ve araç P’deyken önce kayıt al.

```sh
~/ex30-35/pi35 snap before
```

Bilgi-eğlence sistemi yeniden başladıktan sonra ilk turda Companion’ı ve sistem Wi-Fi ayarlarını açma. Pi’yi yeniden başlatma. **Android ex30-pi seçimini sorarsa bir kez Bağlan’a dokun** ve saati kaydet. Hata gelirse fotoğrafını çek. Henüz manuel bağlanma. Termius bağlı kalırsa aşağıdaki kutu yaklaşık dört dakika boyunca üç ölçüm alır.

```sh
sleep 30
~/ex30-35/pi35 snap wake
sleep 65
~/ex30-35/pi35 snap rejoin
sleep 145
~/ex30-35/pi35 snap after
~/ex30-35/pi35 pack
```

**Wi-Fi tanılama** ekranını aç. İlk taramadan son olaya kadar fotoğraf al. En yeni kayıt üsttedir. Mümkünse ikinci turu **İkisi de** seçiliyken tekrarla. Telefonun Bluetooth bağlantısını ve Companion BLE’nin dönüşünü ayrı ayrı not et.

- **Pi TCP connected and hello sent** başarı işaretidir. Yalnızca **Pi name seen** görülmesi ağ adının taramada bulunduğunu gösterir.
- Ağ eşleşirse otomatik bağlantı için 5 saniye tanınır. İlk hedefli isteğin süresi seçim penceresi dahil en fazla 90 saniyedir. Android daha erken sonlandırabilir.
- İlk başarısızlıktan en az 30 saniye sonra aynı erişim noktası yeni bir taramada eşleşirse P’de ve ekran açıkken **retry 1/1** bekle. Tam 30. saniyede istek bekleme. Tarama aralıkları uzayabilir. İkinci başarısızlıkta otomatik katılım izlenmeye devam eder.
- **ended · Android onUnavailable** ile **released by app** satırlarını, süreyi ve hemen öncesindeki olayları kaydet. Hata tekrar ederse önce kaydı al, sonra tanılamadaki **Wi-Fi’yi tekrar dene** düğmesini bir kez kullan. Gerekirse en son araç Wi-Fi ayarlarından elle katıl. Hangi yöntemle bağlandığını belirt.

## Bluetooth LE, iki bağlantı ve navigasyon

Aşağıdaki komut gizli kodu gösterir. **Çıktıyı paylaşma, fotoğrafını çekme.** Daha önce doğru kodu kaydettiysen yeniden girmen gerekmez.

```sh
~/ex30-35/pi35 key
```

**Ekranı ayarla → İkisi de** seç. İlk kurulum penceresi açılırsa 32 karakteri gir, **Kaydet ve bağlan** seç ve Yakındaki cihazlar iznini ver. Mevcut kodu düzeltmek için **Bluetooth LE ayarları** satırını kullan. Araç Bluetooth menüsünden Pi eşleştirmesi yapma. Batarya ekranında **Bağlı · çift yönlü veri** ve güncel ölçümleri kontrol et.

```sh
sleep 15
~/ex30-35/pi35 snap mixed
```

İki bağlantı güncelse Pi’de **source=tcp**, AAOS batarya kartında **BLE** bekle. **writes_ok** ve **reads** art arda gelen aralıklarda pozitif, **rejected=0** olmalı. Sayaçlar beş saniyelik pencereler içindir.

**Bluetooth LE** seç, **Google Haritalar navigasyonu** açık kalsın. Haritalar paylaşımına izin verilmiş olmalı. Bir rota başlat. Pi kaydında **Wi-Fi navigation only**, **tcp=True** ve **source=ble** birlikte görülebilir. P konumunda yolculuk paneli gösterilir. Yönlendirme görünümünü kontrol etmek için sürüş sırasında ekrana veya telefona müdahale etme.

```sh
sleep 10
~/ex30-35/pi35 snap only
```

Navigasyonu Companion ayarından geçici kapat. Uygulamayı arka plana al. Müzik sürerken aşağıdaki komutla kontrol et. İstersen parkta kısa bir normal görüşme yap ve sesin araçtan geldiğini doğrula.

```sh
sleep 65
~/ex30-35/pi35 snap bg
```

**tcp=False**, **source=ble** ve taze veriler bekle. Telefon, müzik veya görüşmede kesinti varsa baştaki geri dönüşü kullan. Navigasyonu ve **İkisi de** seçimini geri aç.

## İki bağımsız kaynak

**Pi ekranındaki veri kaynakları** bölümünde önce her iki ayarı **Araç (AAOS)** yap. Ardından yalnızca **Ortalama tüketim** seçimini **Batarya (BMS)** yap. Sonra ana şarjı da BMS’ye geçir. Her değişiklikten sonra aşağıdaki bloğu çalıştır. Son durumda ana şarjı tekrar **Araç (AAOS)** yapıp tüketimi BMS’de bırakabilirsin.

```sh
sleep 5
~/ex30-35/pi35 snap live
```

**DISPLAY** içindeki **soc_source** ve **consumption_source** seçimlerini, **soc_active** ve **consumption_active** ise kullanılan kaynakları gösterir. BMS verisi eskirse güncel AAOS’a dönüş olabilir. Ana göstergede BMS yüzdesi araçtan farklı olabilir. Kaynak değişikliği yolculuğu sıfırlamamalı.

## Tüketimi karşılaştır

Önce başlangıç kaydı al. Normal sürüş sırasında telefonla işlem yapma. Birkaç kilometrelik yolculuktan sonra yeniden P’ye alınca ikinci kutuyu çalıştır. Araçtaki yolculuk ortalamasını, Pi ekranını ve yaklaşık mesafeyi not et. Sağlıklı kıyas için sonraki şarjdan sonra iki hesabın aynı mesafeyi kapsadığı bir turu da karşılaştır.

```sh
~/ex30-35/pi35 snap before
```

```sh
~/ex30-35/pi35 snap after
~/ex30-35/pi35 pack
```

**aaos_kwh_per_100km** kalan enerji değişimini, **bms_kwh_per_100km** gerilim ve akımdan zamana göre toplanan net enerjiyi kullanır. Geri kazanım düşülür. En az 1 km ve geçerli ölçüm gerekir. AAOS enerji değeri henüz düşmemişse ortalama boş kalabilir. **partial=True** BMS hesabının daha kısa bir dönemi kapsadığını gösterir. **bms_km** ile doğrula. Yüksek ondalık hassasiyeti doğruluk kanıtı sayma.

## Kayıt ve eski servise dönüş

Eski Pi yazılımına döneceksen önce Companion’da şarjı ve tüketimi **Araç (AAOS)**, bağlantıyı **Wi-Fi** seç. BLE kodu saklanabilir. Kayıt al ve yalnızca geçici Pi ayarını kaldır.

```sh
~/ex30-35/pi35 snap end
~/ex30-35/pi35 pack
~/ex30-35/pi35 restore
systemctl show driver-display --no-pager -p ActiveState -p WorkingDirectory
```

**RESTORED** veya **No test override**, **active** ve ilk dizini doğrula. Bu komut ağ profilini değiştirmez. SFTP ile ana dizindeki son **ex30-35-…zip** paketlerini indir. Özellikle yeniden başlatma ve sürüş sonrası paketlerini sakla. Zaman bilgisi ve batarya ölçümleri içerir. Yalnızca gerekli ZIP’leri, tanılama fotoğraflarını ve notları paylaş. Kod, parola, ağ adresleri ve kişisel rota bilgilerini fotoğrafların dışında bırak.
