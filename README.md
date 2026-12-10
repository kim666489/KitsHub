# KitsHub

KitsHub เป็นบริการ Git แบบ local-host เขียนด้วย Java โดยนำ workflow พื้นฐานของการโฮสต์ repository มาแยกเป็นโมดูล ได้แก่ บัญชีผู้ใช้, Git repository, การควบคุมสิทธิ์, เว็บ UI/API, collaboration และงานดูแลระบบ ตัวจัดเก็บใช้รูปแบบ Git มาตรฐานผ่าน Git CLI และ `git-http-backend` ไม่ได้คัดลอกซอร์สโค้ดหรือทรัพย์สินของ GitHub

KitsHub เหมาะกับการทดลองและใช้งานในเครือข่ายที่ควบคุมได้ ไม่ใช่ GitHub ที่ทดแทนกันได้ทุกฟีเจอร์ และยังต้องทบทวนความปลอดภัยก่อนนำไปใช้จริงใน production

## สารบัญ

- [ความสามารถและข้อจำกัด](#ความสามารถและข้อจำกัด)
- [สถาปัตยกรรม](#สถาปัตยกรรม)
- [ข้อกำหนด](#ข้อกำหนด)
- [ติดตั้งและเริ่มต้นใช้งาน](#ติดตั้งและเริ่มต้นใช้งาน)
- [ใช้งาน Git ผ่าน HTTP](#ใช้งาน-git-ผ่าน-http)
- [คำสั่ง CLI](#คำสั่ง-cli)
- [การตั้งค่า](#การตั้งค่า)
- [REST API](#rest-api)
- [ข้อมูลและสำรองข้อมูล](#ข้อมูลและสำรองข้อมูล)
- [ทดสอบ](#ทดสอบ)
- [ความปลอดภัยและข้อจำกัด](#ความปลอดภัยและข้อจำกัด)
- [แก้ปัญหาเบื้องต้น](#แก้ปัญหาเบื้องต้น)

## ความสามารถและข้อจำกัด

- สร้าง private/public repositories และจัดการสมาชิกด้วย role `reader` หรือ `writer`
- ใช้ Git จริงผ่าน HTTP สำหรับ `clone`, `fetch` และ `push`; bare repositories เก็บ commit, branch และ history ตามรูปแบบ Git
- หน้าเว็บภาษาไทยสำหรับ login, สร้างและเลือก repository, ดูไฟล์/commit, จัดการสมาชิก, issues, pull requests และ notifications
- เก็บ issues, comments, pull request metadata, reviews และ notifications แยกตาม repository
- มี CLI สำหรับจัดการ repository/ไฟล์แบบเดิม, audit log และ backup/restore
- สร้าง config เริ่มต้นเมื่อยังไม่มี, migrate config เดิมให้รองรับ LAN และบันทึก server lifecycle/connection/error ลง SQLog ใน `logs/main.log`
- บริการเว็บ bind ที่ `127.0.0.1` เป็นค่าเริ่มต้น และบังคับใช้ TLS หากจะ bind เว็บนอก loopback

**ข้อจำกัดของรุ่นนี้:** Pull request เก็บข้อมูลหัวข้อ รายละเอียด และชื่อ branch ต้นทาง/ปลายทาง แต่ยังไม่เปรียบเทียบ diff หรือ merge branch ให้อัตโนมัติ การจัดการ collaboration ผ่านหน้าเว็บ/API เป็น metadata ไม่ใช่ระบบ issue-tracking ที่มี workflow เต็มรูปแบบ

## สถาปัตยกรรม

```text
Browser ───────────────┐
Git CLI ── HTTP ───────┼── KitsWebServer (webPort)
                       │     ├── REST API + web/index.html
                       │     └── KitsGitHttpHandler → git-http-backend
KitsClient ── TCP ───────── KitsServer (serverPort)
                              ├── KitsProtocol / UserStore
                              ├── KitsRepositoryStore (metadata + ACL)
                              ├── KitsGitStore (bare Git + CLI)
                              ├── KitsCollaborationStore
                              └── KitsAuditLog / KitsBackup
```

ไฟล์ Java จัดกลุ่มตามหน้าที่:

| โมดูล | หน้าที่ |
| --- | --- |
| `Main.java` | โหลด `config/config.json` และเริ่ม server, client, backup หรือ restore |
| `KitsServer.java`, `KitsClient.java`, `KitsProtocol.java` | TCP server/client, สมัครและยืนยันตัวตน, เข้ารหัส channel และ CLI |
| `KitsRepositoryStore.java` | repository metadata, visibility, owner และ collaborator ACL |
| `KitsGitStore.java`, `KitsGitHttpHandler.java` | สร้างและดูแล bare Git repositories, file/commit lookup และ Git smart HTTP |
| `KitsWebServer.java`, `web/index.html` | เว็บ UI, REST API, web sessions และตัวเลือก TLS |
| `KitsCollaborationStore.java` | issues, comments, pull requests, reviews และ notifications |
| `KitsAuditLog.java`, `KitsBackup.java` | audit log แบบ JSONL และ ZIP backup/restore |

## ข้อกำหนด

- JDK 17 ขึ้นไป
- GNU Make
- ติดตั้ง Git CLI และเรียก `git` จาก `PATH` ได้
- บน Windows ใช้ Git for Windows ซึ่งมี `git-http-backend.exe`; หากตรวจหา backend อัตโนมัติไม่สำเร็จ ให้ระบุพาธใน `gitHttpBackend`

ตรวจสอบเครื่องมือก่อนเริ่ม:

```powershell
java -version
make --version
git --version
```

## ติดตั้งและเริ่มต้นใช้งาน

### Windows (PowerShell)

1. สร้าง config ในเครื่องจากไฟล์ตัวอย่าง (ทำครั้งแรกหลัง clone เท่านั้น):

   ```powershell
   Copy-Item .\config\config.example.json .\config\config.json
   ```

2. คอมไพล์:

   ```powershell
   make build mode=windows
   ```

3. เริ่ม server และเปิดหน้าต่างนี้ค้างไว้:

   ```powershell
   java '-Dfile.encoding=UTF-8' -cp ".\bin;.\libs" Main server
   ```

   หากยังไม่มี `config/config.json` โปรแกรมจะสร้าง config เริ่มต้นให้อัตโนมัติ โดย TCP bind ที่ `0.0.0.0:6000` และเว็บ UI/API/Git HTTP ใช้ HTTPS ที่ `https://0.0.0.0:8080`. เมื่อ TLS keystore ยังไม่มี server จะสร้าง self-signed certificate พร้อม SAN ของ IP interfaces ที่ตรวจพบ แล้วบันทึก config และ keystore ให้เอง. จากอุปกรณ์อื่นให้ใช้ IP ของ NAS เช่น `https://192.168.1.63:8080`; KitsClient บนอุปกรณ์อื่นต้องตั้ง `targetHost` เป็น IP/DNS ของ NAS ไม่ใช่ `127.0.0.1`.

4. เปิด PowerShell อีกหน้าต่างแล้วสมัครบัญชี:

   ```powershell
   java '-Dfile.encoding=UTF-8' -cp ".\bin;.\libs" Main client reg
   ```

   ป้อน username และ password เมื่อโปรแกรมถาม หากเป็น client บนอีกเครื่อง ให้นำ `config\server_public.key` จาก server ไปใส่ในโฟลเดอร์ `config` ของ client ก่อนสมัคร/ล็อกอิน ห้ามแทนที่หรือเผยแพร่ private key

5. เปิด `https://localhost:8080` ในเบราว์เซอร์ แล้วล็อกอินด้วยบัญชี KitsHub. Certificate ที่สร้างเองอาจทำให้ browser เตือนจนกว่าจะ trust certificate

### Linux

```sh
cp config/config.example.json config/config.json
make build mode=linux
java -Dfile.encoding=UTF-8 -cp "./bin:./libs" Main server
```

ใน terminal อีกหน้าต่าง:

```sh
java -Dfile.encoding=UTF-8 -cp "./bin:./libs" Main client reg
```

จากนั้นเปิดเว็บที่ `https://<NAS-IP>:8080`; config เริ่มต้นเปิด TLS และสร้าง keystore ให้อัตโนมัติเมื่อเริ่ม server ครั้งแรก

### สร้าง repository

สร้าง repository ผ่านเว็บได้ โดยเลือก visibility ตอนสร้าง หรือใช้ CLI:

```powershell
java '-Dfile.encoding=UTF-8' -cp ".\bin;.\libs" Main client repo create demo
java '-Dfile.encoding=UTF-8' -cp ".\bin;.\libs" Main client repo list
```

CLI สร้าง repository แบบ private โดยค่าเริ่มต้น คำสั่ง repository จะล็อกอินผ่าน TCP และถาม password

## ใช้งาน Git ผ่าน HTTP

รูปแบบ remote:

```text
http[s]://<web-host>:<web-port>/git/<owner>/<repository>.git
```

ตัวอย่าง clone repository ของผู้ใช้ `alice`:

```powershell
git clone https://127.0.0.1:8080/git/alice/demo.git
```

สำหรับ private repository Git จะถาม credentials; ใช้ username/password ของ KitsHub. Public repository เปิดให้อ่านได้โดยไม่ล็อกอิน. `push` ต้องเป็นเจ้าของ repository หรือ collaborator ที่มี role `writer`; `reader` อ่าน/clone ได้แต่ push ไม่ได้
เมื่อใช้ self-signed certificate ให้ติดตั้ง certificate/CA ให้ Git trust ก่อนใช้งาน แทนการปิดการตรวจ certificate ใน production.

หลังแก้ไฟล์ใน working tree ให้ commit และ push ตาม workflow Git ปกติ:

```powershell
git status
git add .
git commit -m "Describe the change"
git push
```

กำหนดชื่อผู้เขียน commit ต่อ repository ได้ตามปกติ:

```powershell
git config user.name "Alice"
git config user.email "alice@localhost"
```

สำหรับ public repo ให้ระวังว่าเนื้อหาเปิดให้อ่านโดยไม่ต้องล็อกอิน ไม่ควรใช้เป็นที่เก็บข้อมูลลับ

## คำสั่ง CLI

รันจาก root ของโครงการ โดยแทน `.\bin;.\libs` ด้วย `./bin:./libs` บน Linux:

```powershell
$cp = ".\bin;.\libs"
java -cp $cp Main client ping
java -cp $cp Main client reg
java -cp $cp Main client login
java -cp $cp Main client put .\local-file.txt
```

คำสั่ง repository:

```powershell
java -cp $cp Main client repo create <name>
java -cp $cp Main client repo list
java -cp $cp Main client repo files <repository>
java -cp $cp Main client repo put <repository> <local-file> [remote-path]
java -cp $cp Main client repo get <repository> <remote-path> [local-file]
java -cp $cp Main client repo visibility <repository> <private|public>
java -cp $cp Main client repo share <repository> <username> <reader|writer>
java -cp $cp Main client repo unshare <repository> <username>
java -cp $cp Main client repo rename <repository> <new-name>
java -cp $cp Main client repo delete <repository>
```

`repo put` และ `repo get` จำกัดไฟล์ไว้ไม่เกิน 1 GiB ต่อไฟล์ คำสั่ง `repo put` จะใช้ชื่อไฟล์ต้นทางเป็น remote path หากไม่กำหนด; `repo get` จะบันทึกด้วยชื่อจาก remote path หากไม่ระบุชื่อไฟล์ปลายทาง

สำรองและกู้คืนข้อมูล:

```powershell
java -cp $cp Main backup .\kitshub-backup.zip
java -cp $cp Main restore .\kitshub-backup.zip .\restored-kitshub
```

restore ต้องระบุ destination directory ที่ยังไม่มีอยู่ คำสั่ง restore เป็นการแตกข้อมูลลงโฟลเดอร์ปลายทาง ไม่ได้สลับข้อมูลของ server ที่กำลังทำงานโดยอัตโนมัติ

## การตั้งค่า

คัดลอก `config/config.example.json` เป็น `config/config.json` แล้วแก้ไขเฉพาะไฟล์ในเครื่อง ไฟล์จริงถูกละเว้นโดย `.gitignore` เพื่อป้องกันการ push password หรือค่าที่เป็นความลับ

| ค่า | ค่าเริ่มต้น | ความหมาย |
| --- | --- | --- |
| `debug` | `false` ในตัวอย่าง | เปิดข้อความ debug |
| `targetHost`, `targetPort` | `127.0.0.1`, `6000` | ปลายทางที่ KitsClient เชื่อมต่อ |
| `serverHost`, `serverPort` | `0.0.0.0`, `6000` | interface/port ของ TCP server |
| `MaxUserThread` | `10` | จำนวน worker สำหรับ TCP connections |
| `webHost`, `webPort` | `0.0.0.0`, `8080` | interface/port ของเว็บ, API และ Git HTTP |
| `webThreads` | `8` | จำนวน worker สำหรับเว็บ |
| `webTlsEnabled` | `true` | เปิด HTTPS; สร้าง self-signed keystore อัตโนมัติเมื่อยังไม่มี |
| `webKeyStore` | ว่างก่อน server เริ่มครั้งแรก | พาธ PKCS12 keystore; ค่าเริ่มต้นหลัง bootstrap คือ `config/web-keystore.p12` |
| `webKeyStoreType` | `PKCS12` | ชนิด keystore |
| `webKeyStorePassword` | ว่าง | password ของ keystore; แนะนำให้ใช้ environment variable แทน |
| `gitHttpBackend` | ว่าง | พาธ `git-http-backend`; ว่างเพื่อค้นหาจาก Git installation |
| `maxTransferBytes` | `1073741824` | ขีดจำกัด transfer เป็น byte (1 GiB) สำหรับ server-side Git/ข้อมูล |

ตั้ง password ของ keystore ผ่าน environment variable `KITSHUB_WEB_KEYSTORE_PASSWORD` ได้ โดยค่านี้มีลำดับความสำคัญเหนือ `webKeyStorePassword` ในไฟล์ config. เมื่อโปรแกรมสุ่ม password และสร้าง keystore ให้อัตโนมัติ จะเก็บ password ใน `config/config.json` ซึ่งจำกัด permission เป็น owner-only บนระบบ POSIX.

สำหรับ Linux ใช้ `bash setupTLS.sh` เพื่อเปิด TLS ผ่านเมนูจัดการสอดคล้องกับ `config/config.json` ของ KitsHub. เลือก `[4] Enable TLS` เพื่อสร้าง keystore ให้อัตโนมัติหากยังไม่มี แล้วตั้งค่า TLS และ `webHost` เป็น `0.0.0.0`; certificate ที่สร้างใหม่จะใส่ SAN ของ IPv4 ที่เครื่องมีขณะสร้าง เพื่อให้ URL แบบ IP ใช้งานได้ เมื่อปิด TLS จะคืน `webHost` เป็น `127.0.0.1` เพื่อไม่เปิด plain HTTP ออกเครือข่าย

หลังเปิด TLS เมนูจะแสดง LAN URL ที่ตรวจพบ เช่น `https://192.168.1.63:8080`. หาก browser เตือน certificate ให้ตรวจว่ากำลังใช้ IP ที่แสดงไว้; certificate ที่สร้างเองยังไม่ trusted โดยอัตโนมัติ ต้องติดตั้ง certificate/CA ให้ trusted หากต้องการเอาคำเตือนออก. หากเชื่อมต่อ timeout ให้เปิด inbound TCP `webPort` ใน firewall สำหรับ subnet ของ LAN เท่านั้น

การเปิดเว็บกับการเปิด KitsServer TCP เป็นคนละ listener. ถ้าต้องการใช้ `kits client ping` หรือ KitsClient จากอุปกรณ์อื่น ให้เลือก `[9] Configure KitsServer TCP bind` แล้วเลือก `[1]` เพื่อ bind `serverHost` เป็น `0.0.0.0`; restart server หลังเปลี่ยนค่า. บนอุปกรณ์ client ตั้ง `targetHost` เป็น IP/DNS ของ NAS และ `targetPort` ให้ตรงกับ `serverPort` (ปกติ `6000`). การ ping แบบ ICMP ไม่ได้ทดสอบ TCP port นี้

ใน LAN ให้ firewall อนุญาต TCP `serverPort` จาก subnet ที่เชื่อถือได้. หากต้องการเข้าจาก Internet เพิ่มเติม ต้องตั้ง static/reserved LAN IP ให้ NAS, ทำ port forwarding ของ TCP `serverPort` ที่ router ไปยัง NAS, เปิด firewall อย่างจำกัด และใช้ public IP หรือ DDNS เป็น `targetHost` บนอุปกรณ์ client; KitsHub ไม่ได้ตั้งค่า router/NAT ให้เอง. อย่าเปิดพอร์ตให้สาธารณะเกินจำเป็น

เมื่อ `webTlsEnabled` เป็น `false` server จะไม่ยอม bind เว็บกับ address ที่ไม่ใช่ loopback. config เก่าจะถูก migrate ครั้งเดียวเป็น LAN bind (`configVersion: 2`); ผู้ใช้ยังตั้ง `serverHost`/`webHost` เป็น `127.0.0.1` ภายหลังได้เอง. การ bind `0.0.0.0` รับทุก interface จึงควรจำกัด firewall และระวังการทำ port-forward สู่ Internet:

1. สร้าง/ติดตั้ง PKCS12 keystore ที่เหมาะกับ host name และ certificate ของระบบ
2. ตั้ง `webTlsEnabled` เป็น `true`, กำหนด `webKeyStore` และตั้ง `KITSHUB_WEB_KEYSTORE_PASSWORD`
3. กำหนด `webHost` เป็น address ที่ต้องการ และจำกัด firewall ให้เข้าถึงได้เท่าที่จำเป็น
4. ใช้ `https://` สำหรับเว็บและ Git remote; ตรวจสอบ certificate trust จาก client

อย่าเปิด plain HTTP ออกสู่เครือข่าย: Git HTTP ใช้ HTTP Basic authentication และ HTTP ที่ไม่มี TLS ไม่เข้ารหัส credentials ระหว่างทาง

## REST API

API ใช้ JSON; `POST /api/login` รับ `username` และ `password` แล้วคืน session token อายุ 12 ชั่วโมง หลัง login ส่ง token ใน header `Authorization: Bearer <token>`. หน้าเว็บใช้งาน API นี้ให้อัตโนมัติ

| Method | Path | สิทธิ์/การทำงาน |
| --- | --- | --- |
| `POST` | `/api/login` | Login |
| `GET` | `/api/me` | ดูข้อมูล session ปัจจุบัน |
| `POST` | `/api/logout` | ออกจากระบบและยกเลิก token |
| `GET`, `POST` | `/api/repos` | รายการที่เข้าถึงได้ / สร้าง repository |
| `GET`, `PATCH`, `DELETE` | `/api/repos/{owner}/{repo}` | ดู / แก้ visibility หรือชื่อ / ลบ; เฉพาะ owner จัดการ |
| `PUT`, `DELETE` | `/api/repos/{owner}/{repo}/collaborators/{username}` | เพิ่ม/เปลี่ยน role หรือเอาสมาชิกออก; เฉพาะ owner |
| `PUT` | `/api/repos/{owner}/{repo}/visibility` | เปลี่ยนเป็น `private` หรือ `public`; เฉพาะ owner |
| `GET` | `/api/repos/{owner}/{repo}/files` | รายการไฟล์ใน commit ล่าสุด |
| `GET` | `/api/repos/{owner}/{repo}/commits` | ประวัติ commit ล่าสุด (สูงสุด 50) |
| `GET`, `POST` | `/api/repos/{owner}/{repo}/issues` | ดู issues / สร้าง issue; การสร้างต้องมีสิทธิ์เขียน |
| `POST` | `/api/repos/{owner}/{repo}/issues/{id}/comments` | เพิ่ม comment; ต้องมีสิทธิ์เขียน |
| `GET`, `POST` | `/api/repos/{owner}/{repo}/pulls` | ดู / สร้าง pull request metadata; การสร้างต้องมีสิทธิ์เขียน |
| `POST` | `/api/repos/{owner}/{repo}/pulls/{id}/reviews` | ส่ง review; ต้องมีสิทธิ์เขียน |
| `GET` | `/api/notifications` | ดู notifications ของผู้ใช้ |

Login request ตัวอย่าง:

```http
POST /api/login
Content-Type: application/json

{"username":"alice","password":"<password>"}
```

อย่านำ password หรือ bearer token จริงใส่ในเอกสาร, command history หรือ issue ที่แชร์ต่อสาธารณะ

## ข้อมูลและสำรองข้อมูล

| Path | ข้อมูล |
| --- | --- |
| `data/users.db` | บัญชีผู้ใช้และ password hashes |
| `data/repositories/` | repository metadata, visibility และ ACL |
| `data/git/<owner>/<repo>.git/` | bare Git repositories |
| `data/collaboration/` | issues, comments, pulls, reviews และ notifications |
| `data/tmp/` | temporary workspaces สำหรับ Git operations |
| `config/` | config ในเครื่องและกุญแจที่ใช้กับ client/server |
| `logs/main.log` | SQLog events ของ server |
| `logs/audit.jsonl` | audit events ของการกระทำ |
| `logs/archive/` | SQLog archives เมื่อเปิด `SaveLastLog` และ log ถึงขนาดกำหนด |

คำสั่ง backup รวม `data/` และ `config/` ไว้ใน ZIP; อย่าวาง archive ใน repository สำหรับ push และอย่าแชร์ archive สาธารณะ เพราะมีฐานข้อมูลผู้ใช้และกุญแจประจำเครื่อง ตรวจสอบการกู้คืนโดย restore ไปยัง directory ใหม่และปกป้องสำเนาสำรองด้วยสิทธิ์ไฟล์/การเข้ารหัสที่เหมาะสม

ก่อนอัปเกรดหรือย้ายเครื่อง ให้หยุด server แล้วสำรองข้อมูล จากนั้นเก็บ backup ไว้นอก directory ที่ server ใช้งานอยู่

## ทดสอบ

จาก PowerShell ที่ root ของโครงการ:

```powershell
make build mode=windows
javac -d .\bin -encoding UTF-8 -cp ".\bin;.\libs" .\test\*.java
java -cp ".\bin;.\libs" KitsRepositoryStoreTest
java -cp ".\bin;.\libs" KitsGitStoreTest
java -cp ".\bin;.\libs" KitsOperationsTest
java -cp ".\bin;.\libs" KitsBootstrapTest
java -cp ".\bin;.\libs" KitsTlsBootstrapTest
java -cp ".\bin;.\libs" KitsRepositoryIntegrationTest
java -cp ".\bin;.\libs" KitsWebIntegrationTest
```

`KitsBootstrapTest` ทดสอบ config เริ่มต้นและการ migrate bind; `KitsTlsBootstrapTest` ทดสอบ keystore, HTTPS และ SQLog; `KitsWebIntegrationTest` ทดสอบเว็บ API และ Git HTTP workflow; `KitsRepositoryIntegrationTest` ทดสอบ encrypted TCP workflow และ bind ทุก interface. Integration tests เปิด server ชั่วคราวและใช้ temporary directories.

## ความปลอดภัยและข้อจำกัด

- รหัสผ่านบัญชีเก็บเป็น PBKDF2 hash; web login มี session token และจำกัดการลอง login
- TCP client/server ใช้ key-based handshake และเข้ารหัสข้อมูลหลังยืนยันตัวตน; client pin `server_public.key`
- Git HTTP ใช้ Basic authentication; ให้ใช้ TLS นอก localhost
- `data/` และ bare Git objects ไม่ได้เข้ารหัส at-rest โดย KitsHub
- Public repositories เปิดให้อ่านโดยไม่ต้องล็อกอิน; ตรวจ visibility และ ACL ก่อนใส่ข้อมูล
- ปกป้อง private keys, config จริง, logs และ backup; ห้าม push สิ่งเหล่านี้เข้า source control
- ก่อนใช้งานจริง ให้ประเมินการเปิดเผยพอร์ต, firewall, TLS/certificate rotation, backup retention, file permissions และแผนกู้คืน

## แก้ปัญหาเบื้องต้น

| อาการ | แนวทางตรวจสอบ |
| --- | --- |
| `config/config.json` not found | server สร้าง config เริ่มต้นเอง; ถ้าต้องการเริ่มจาก template ให้คัดลอก `config/config.example.json` |
| `git` หรือ `git-http-backend` not found | ตรวจ `git --version`; หาก backend ไม่ถูกพบ ให้ตั้ง `gitHttpBackend` เป็นพาธเต็ม |
| เว็บเริ่มไม่ได้เพราะ port ถูกใช้งาน | ตรวจ process ที่ใช้ `webPort`/`serverPort` หรือเปลี่ยน port ใน config |
| bind เว็บนอก localhost แต่ TLS ปิด | เปิด TLS และกำหนด keystore ก่อนเปลี่ยน `webHost` |
| client หา server ไม่พบหรือยืนยันตัวตนล้มเหลว | ตรวจ `targetHost`/`targetPort`, ตรวจว่า server ทำงาน และ copy `server_public.key` จาก server ที่ถูกต้อง |
| clone private repo ได้ `authentication required` | ตรวจ username/password และยืนยันว่าบัญชีมีสิทธิ์อ่าน repository |
| push ถูกปฏิเสธ | ตรวจว่าเป็น owner หรือมี collaborator role `writer`; `reader` push ไม่ได้ |
| TLS เปิดแต่เริ่มเว็บไม่ได้ | ตรวจพาธ/ชนิด keystore และ `KITSHUB_WEB_KEYSTORE_PASSWORD` |
# KitsHub
