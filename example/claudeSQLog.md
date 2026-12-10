## 1. โครงสร้างโปรเจกต์

```
MyProject/
├── src/
│   ├── sqlog/        ← โฟลเดอร์ที่วางไว้แล้ว (package sqlog)
│   └── Main.java     ← โค้ดของคุณ
└── logs/             ← โฟลเดอร์เก็บ log (ต้องสร้างเอง)
```

ใน `Main.java` เขียน `import sqlog.*;` ตั้ง Language level ของโปรเจกต์เป็น **Java 17+** และตั้ง encoding เป็น UTF-8 ใน IDE (IntelliJ: Settings → Editor → File Encodings) ไม่งั้นภาษาไทยในโค้ดจะเพี้ยน

## 2. เริ่มต้นและเขียน log

```java
import sqlog.*;
import java.nio.file.*;

public class Main {
    public static void main(String[] args) throws Exception {
        Path dir = Path.of("logs");
        Files.createDirectories(dir);          // loadLogs ไม่สร้างโฟลเดอร์ให้

        SQLogError r = SQLog.loadLogs(dir);    // ต้องเรียกก่อนเขียน log ทุกครั้ง
        if (r != SQLogError.SUCCESS) { System.err.println(r); return; }

        SQLog.logInfo ("auth",   "user login สำเร็จ");
        SQLog.logWarn ("net",    "response ช้า 3s");
        SQLog.logError("db",     "timeout after 30s");
        SQLog.logDebug("cache",  "hit ratio 0.92");

        SQLog.append("CUSTOM", "my module", "tag อะไรก็ได้");   // กำหนด tag เอง
    }
}
```

- `loadLogs` สร้าง `logs/init.json` และ `logs/main.log` ให้อัตโนมัติถ้ายังไม่มี
- ทุก method คืนค่า `SQLogError` (`SUCCESS`, `NOT_OPEN` ฯลฯ) ไม่ throw exception
- แต่ละบรรทัดมีรูปแบบ `[TAG] [เวลา] [config] "content"` โดย tag และ config จะถูกแปลงช่องว่างเป็น `_` และ `[ ]` เป็น `( )` ส่วน content จะ escape `"`, `\`, และขึ้นบรรทัดใหม่ ทำให้ 1 log เป็น 1 บรรทัดเสมอ
- เรียกจากหลาย thread ได้ปลอดภัย

## 3. ตั้งค่าใน `logs/init.json`

```json
{
    "MainLogsFile": "main.log",
    "SaveLastLog": false,
    "LogSaveInit": {},
    "MaxLogSize": 4000
}
```

| key | ความหมาย |
|---|---|
| `MainLogsFile` | ชื่อไฟล์ log หลัก |
| `MaxLogSize` | ขนาดสูงสุดต่อไฟล์ (KB) พอเต็มจะ rotate |
| `SaveLastLog` | `true` = ย้ายไฟล์เต็มไปเก็บใน `logs/archive/` พร้อม timestamp, `false` = ล้างทิ้ง |

ตั้งจากโค้ดได้ด้วย `SQLog.setMaxLogSizeKB(500)` และ `SQLog.setSaveLastLog(true)`

## 4. อ่านและ query log

```java
SQLogEngine.parse(SQLog.getLogPath());   // โหลดไฟล์เข้า memory ก่อน query

SQLogEngine.doString("search * where tag = \"ERROR\" order by time desc limit 10");
```

`doString` จะพิมพ์ผลเป็นตารางออก stdout และคืน `EngineError` (`SUCCESS`, `INVALID_INPUT` ถ้า syntax ผิด, `RUNTIME_ERROR` ถ้า query ผิดตอนรัน) ข้อความ error ล่าสุดดูได้จาก `SQLogEngine.getLastError()`

**ดึงผลมาใช้ในโค้ดต่อ:**

```java
SQLogEngine.doString("search where tag in (\"WARN\", \"ERROR\")");
for (LogLine l : SQLogEngine.getResult()) {
    System.out.println(l.time() + " " + l.config() + " -> " + l.content());
}
```

`getResult()` เก็บผลของ `search`, `head`, `tail` ครั้งล่าสุด ส่วน `getLogBuffer()` คือ log ทั้งหมดที่โหลดอยู่

## 5. ภาษา query (ไม่สนตัวพิมพ์เล็ก/ใหญ่ ใส่ `;` หรือไม่ใส่ก็ได้)

```sql
search * where tag = "ERROR" order by time desc limit 20
search tag, config where content contains "timeout" and not config like "test%"
search distinct config where tag in ("WARN", "ERROR")
search where time between "2026-12-08T00:00:00" and "2026-12-08T23:59:59"
search where content regex "err(or)?\\d+"
search where id >= 100 limit 10 offset 20

count
count where tag = "ERROR"
count group by tag

head 5          tail 5
show tags       show configs       show stats

delete where tag = "DEBUG"     -- ลบใน memory เท่านั้น
save "clean.log"               -- เขียนที่เหลือลงไฟล์
load "other.log"
clear
help
```

- field ที่ใช้ได้: `id`, `tag`, `time`, `config`, `content`
- เงื่อนไข: `= != <> < > <= >=`, `like`, `contains`, `regex`, `in`, `between` และใส่ `not` ได้ รวมกันด้วย `and`, `or`, `( )`
- `like` ใช้ `%` แทนกี่ตัวก็ได้ และ `_` แทน 1 ตัว
- ใน Java string ต้อง escape เครื่องหมาย `"` เป็น `\"` และ `\` เป็น `\\` เช่น regex `\d+` ต้องเขียนใน query เป็น `\\d+` และในโค้ด Java เป็น `\\\\d+`

## 6. ข้อควรระวัง

- `parse` เป็นการอ่านไฟล์เป็น snapshot ถ้าเขียน log เพิ่มหลังจากนั้น ต้อง `parse` ใหม่ถึงจะเห็น
- `delete` แก้แค่ใน memory ไม่แตะไฟล์จริง จนกว่าจะสั่ง `save`
- ไฟล์ log ที่ `parse` ต้องอยู่ในรูปแบบ `[Tag] [time] [config] "content"` เท่านั้น ถ้าไฟล์มีบรรทัดที่ไม่ตรงรูปแบบ จะคืน `INVALID_INPUT`
- path ใน `load` / `save` เป็น path สัมพัทธ์กับ working directory ของโปรแกรม (ใน IntelliJ คือโฟลเดอร์โปรเจกต์)

ถ้าอยากให้ช่วยต่อยอด เช่น ทำ CLI ให้พิมพ์ query แบบโต้ตอบ หรือผูกเข้ากับ `java.util.logging` บอกได้เลยครับ