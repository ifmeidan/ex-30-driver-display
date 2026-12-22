# EX30 · 1.0.16 (38) araç testi

Komutları **Pi’ye bağlı Termius** oturumuna yapıştır. Ayar, ekran ve kayıt işlemlerini araç park halindeyken yap. Normal göstergeyi kullanacağız. Tek tanılama ekranı AAOS’taki Wi-Fi ve BLE tanılama.

## Kesinti olursa

Telefonun araç bağlantısı düşerse veya müzik ya da görüşme kesilirse saati not et. Companion → Ekranı ayarla → **Wi-Fi** seç. Telefon eşleştirmesini koru. Aşağıdaki bloğu yalnızca testi sonlandırmak için kullan.

```sh
~/ex30-35/pi35 snap fail
~/ex30-35/pi35 pack
~/ex30-35/pi35 restore
```

## Sürüm ve bağlantı

Play Internal Testing üzerinden güncelle. **EX30 Companion → Ekranı ayarla → Wi-Fi ve BLE tanılama** üstünde **Derleme 38** yazmalı. Telefonun araca otomatik bağlandığını kontrol et ve Bluetooth üzerinden müzik başlat.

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

Kullanıcı **bigpika**, dal **feat/aaos-battery-lab-ble** olmalı. Normal servis **ex30-git/ex30-companion-runner** dizininden çalışır. Eski deneme hâlâ etkinse önce 9. adımdaki geri dönüşü uygula. Pi tarafındaki yeni komutun adı **pi35 reconnect**.

## Pi kodunu güncelle

**Tek yol seç.** İnternet varsa ilk kutuyu kullan. Önceki testin ZIP dosyaları korunur.

```sh
git -C "$HOME/ex30-35" pull --ff-only &&
git -C "$HOME/ex30-35" log -1 --oneline
```

**Çevrimdışı alternatif** için 07f6cc4 veya 0698cf6 sürümündeki Pi’ye Termius SFTP ile **EX30-Pi-38.bundle** dosyasını doğrudan ana dizine kopyala. Önceki kurulumun BLE paketleri yerinde olmalı. Bu dosya yalnızca ilgili Git değişikliklerini taşır.

```sh
git -C "$HOME/ex30-35" bundle verify "$HOME/EX30-Pi-38.bundle" &&
git -C "$HOME/ex30-35" pull --ff-only "$HOME/EX30-Pi-38.bundle" refs/heads/feat/aaos-battery-lab-ble &&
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

**Kayıt kontrolü** için önce mevcut profille tanılamanın fotoğrafını al. Profili ilk turdan önce silme. İlk otomatik bağlantı denemesinden sonra aynı ağda **Wi-Fi ayarları → Aracın ağlarına ekle** seçeneğini bir kez dene. Kayıtlı doğru parola varsa alanı boş bırak. Araç boş bir ağ ekleme ekranı gösterebilir. Aynı ağı sistem ayarlarından kontrol et. Daha önce kaydedilmiş doğru profili unutma.

- **Companion profile committed** ve **credential readable** uygulamanın korumalı profili kaydedip tekrar okuyabildiğini gösterir. Yeniden başlatmada **Startup profile** satırına da bak.
- **Car Wi-Fi save requested** araç ayarlarına gönderilen istektir. **saved or updated** veya **already exists** araçtan dönen sonuçtur. **save unconfirmed** araçtan kesin kayıt onayı alınamadığını gösterir. **joined=true** tek başına kayıt kanıtı sayılmaz.
- **internet** ağın internet imkânını ilan edip etmediğini, **validated** Android’in doğrulama durumunu gösterir. **validated=false** görüldüğünde TCP çalışmaya devam edebilir. İnternet yok uyarısı çıkarsa saatini ve seçenekleri kaydet.

**tcp=True**, **source=tcp** ve güncel **OBD** bekle. Batarya ekranında Wi-Fi veri yaşı birkaç saniye içinde güncellenmeli. Bu aşamada Android sistemindeki manuel katılımı otomatik bağlantı başarısı sayma.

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

## Yeniden başlatma ve bağlantı süresi

**İkisi de** açıkken ilk turu yap. Hem Pi’nin kendi erişim noktası hem BLE hazır olsun. Wi-Fi koparsa BLE’nin çalışmaya devam etmesi TCP kaybını gizleyebilir. İkisini ayrı ölç. Önce P’de kayıt al.

```sh
~/ex30-35/pi35 snap before
```

Bilgi-eğlence sistemini yeniden başlatırken Pi’yi açık tut. İlk 2 dakika Companion’ı ve sistem Wi-Fi ayarlarını açma. Telefonun araca Bluetooth ile dönmesini, sesin gelmesini ve Pi ekranındaki verinin dönmesini ayrı not et. Android kendiliğinden cihaz seçimi sorarsa yalnızca ex30-pi için **Bağlan** seç. Dokunma saatini kaydet. Hata varsa fotoğrafını çek, henüz manuel katılma. Hiç dokunmadan bağlanma ile kullanıcı onayı sonrası katılımı ayrı kaydet.

```sh
sleep 30
~/ex30-35/pi35 snap wake
sleep 50
~/ex30-35/pi35 snap rejoin
sleep 45
~/ex30-35/pi35 snap after
~/ex30-35/pi35 reconnect
~/ex30-35/pi35 pack
```

**Ekranı ayarla → Wi-Fi ve BLE tanılama** üst bölümünde **Wi-Fi TCP** ve **BLE veri** için ilk bağlantı sürelerini fotoğrafla. Sayaç Companion servisi başlayınca veya uyanınca başlar. İlk TCP selamı ve ilk doğrulanmış çift yönlü BLE verisi ayrı ölçülür. Değerler milisaniyedir. Çizgi henüz başarı kaydedilmediğini gösterir. Uygulamayı açmak sayacı sıfırlamaz. İlk BLE verisi geç geldiyse dokunmadan önce mi sonra mı geldiğini belirt.

- **Exact Pi request submitted** kayıtlı ağa yönelen istektir. Koşullar hazırsa ilk taramayı beklemez. Araç onayı gerekebileceğinden yeni ağ isteği P ve açık ekran bekleyebilir.
- Bağlantı yoksa ilk planlı tarama yaklaşık **+30 sn**, sonraki taramalar **+75, +120, +165 sn** şeklinde gider. Sistem kendisi başka zamanlarda da tarayabilir. **startScan accepted** ile **System scan** farklı olaylardır. Android taramayı reddederse mevcut istek korunur.
- Açık istek ikinci bir seçim penceresiyle değiştirilmez. **Pi matched · keeping active request** bunu gösterir. İstek en fazla 90 sn bekler. Başarısızlıkta 10, 20, ardından 45 sn arayla tekrar denenir. Yeni eşleşme, ilk 10 saniyelik bekleme dolunca denemeyi öne çekebilir.
- **Exact Pi unavailable** satırının sonuna bak. **Pi TCP still connected** varsa ayrı istek bitmiş olsa bile bağlantı çalışıyor olabilir. **Selected Wi-Fi lost**, **blocked**, **validated**, **Pi TCP restored** satırlarını birlikte fotoğrafla.
- **BLE first authenticated two-way data** ilk başarılı gidiş dönüşü, **BLE link lost** kesintiyi gösterir. Tarama en fazla 8 sn sürer. Olağan hatalarda bekleme 1, 2, 3, ardından 5 sn olur. Tarama sınırı veya hazır olmayan Bluetooth sistemi daha uzun beklemeye yol açabilir.

**İkinci tur** için **Aracın ağlarına ekle** işleminin sonucunu kaydet ve aynı testi tekrarla. Sorun çıkarsa önce tanılama fotoğrafını al, sonra **Wi-Fi’yi tekrar dene** seç. En son araç ayarlarından elle katıl. Aynı sırayı gerçek bir kopma yaşarsan da kullan. Normal bir kopmadan sonra araç ayarlarında eşleşme silme. Gerekirse beklemeden Pi özetini tekrar al.

```sh
~/ex30-35/pi35 reconnect
~/ex30-35/pi35 snap after
~/ex30-35/pi35 pack
```

**Pi zamanlaması** son veri zaman aşımından sonraki TCP ve BLE dönüşünü verir. Bu zaman aşımı aracın yeniden başlatıldığı anla aynı değildir. BLE sayaçları yaklaşık 5 saniyelik pencerelerdir. Tek bağlantı kopunca diğer hat Pi’yi güncel tutabilir. Böyle bir durumda en son kesinti satırları ve AAOS tanılaması daha anlamlıdır.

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
