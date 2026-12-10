# KitsHub: แผนพัฒนาและสถานะ

1. [x] **รองรับ Git จริง** — จัดเก็บ repository เป็น bare Git repository และเพิ่ม Git smart HTTP สำหรับ `clone`, `fetch` และ `push`; ยืนยันการ clone/push ผ่าน HTTP ด้วย Git CLI ใน `KitsWebIntegrationTest`
2. [x] **จัดการ repository และสิทธิ์** — เพิ่ม public/private, สมาชิก role `reader`/`writer`, เปลี่ยนชื่อ/ลบ repository และตรวจสิทธิ์; ทดสอบ storage และ encrypted TCP workflow ด้วย `KitsRepositoryStoreTest` และ `KitsRepositoryIntegrationTest`
3. [x] **เพิ่มเครื่องมือทำงานร่วมกัน** — เพิ่ม issues, comments, pull requests, reviews และ notifications ที่เชื่อมกับ repository/ผู้ใช้
4. [x] **สร้างหน้าเว็บ KitsHub** — เพิ่ม login, repository management, ไฟล์/commit, สมาชิก, issues, pull requests และ notifications; ตรวจ API และ Git HTTP ด้วย `KitsWebIntegrationTest`
5. [x] **เตรียมระบบให้ดูแลได้ปลอดภัย** — เพิ่ม audit log, transfer limits, TLS option และ backup/restore; ทดสอบการทำงานของ storage/operations ด้วย `KitsOperationsTest` และ `KitsWebIntegrationTest`
