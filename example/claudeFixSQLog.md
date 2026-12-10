สาเหตุคือ `javac ... ./src/*.java` คอมไพล์เฉพาะไฟล์ที่อยู่ตรงๆ ใน `src/` เท่านั้น ไม่เข้าไปในโฟลเดอร์ย่อย `src/sqlog/` เลยหา package `sqlog` ไม่เจอ

## วิธีแก้: เพิ่ม `-sourcepath ./src`

```make
build:
	javac -encoding UTF-8 -d ./bin -sourcepath ./src -cp "./bin;./libs/*" ./src/*.java
```

`-sourcepath ./src` ทำให้ javac ไปหาและคอมไพล์ `sqlog/*.java` เองทุกครั้งที่มีการ `import sqlog.*` (ตัวอย่างนี้ถือว่าไฟล์ซอร์สอยู่ที่ `src/sqlog/*.java`)

## ที่ผมแก้เพิ่มให้ด้วย

- **`-cp` ใช้ `;` แทน `:`** เพราะคุณอยู่บน Windows ตัวคั่น classpath ของ Windows คือ `;` (Linux/Mac ถึงใช้ `:`) ของเดิม `"./bin:./libs"` จะถูกอ่านเป็น path เดียวที่ไม่มีอยู่จริง
- **`./libs/*`** แทน `./libs` ถ้าในโฟลเดอร์ `libs` เป็นไฟล์ `.jar` ต้องใส่ `/*` ไม่งั้น javac จะไม่เห็น jar เหล่านั้น
- **`-encoding UTF-8`** กันภาษาไทยในซอร์สเพี้ยน (ค่า default บน Windows มักเป็น cp874/cp1252 ซึ่งทำให้คอมไพล์ error ได้)

## ส่วนของ run ก็ต้องใช้ classpath ให้ตรงกัน

```make
run:
	java -Dfile.encoding=UTF-8 -cp "./bin;./libs/*" KitsServer
```

## ถ้าไม่อยากใช้ `-sourcepath`

ระบุไฟล์ให้ครบแทนได้ แต่ต้องมาแก้ทุกครั้งที่เพิ่มไฟล์:

```make
build:
	javac -encoding UTF-8 -d ./bin -cp "./bin;./libs/*" ./src/*.java ./src/sqlog/*.java
```

## เช็คอีกสองอย่าง

- ไฟล์ทั้งหมดใน `src/sqlog/` ต้องขึ้นต้นด้วย `package sqlog;` (ที่ผมทำให้มีครบแล้ว) และชื่อโฟลเดอร์ต้องเป็น `sqlog` ตัวพิมพ์เล็กตรงกัน
- ก่อนเรียก `SQLog.loadLogs(...)` ต้องมีโฟลเดอร์ log อยู่แล้ว เช่น `Files.createDirectories(Path.of("logs"))` ไม่งั้นจะได้ `FOLDER_NOT_FOUND`

ถ้ายังมี error ใหม่ส่งข้อความมาได้เลยครับ