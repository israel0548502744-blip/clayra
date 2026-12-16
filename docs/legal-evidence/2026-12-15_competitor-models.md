# רישיונות של המודלים המתחרים (ענף `sculpzy-model-swap`)

## Hunyuan3D-2mini (Tencent)
- **רישיון:** Tencent Hunyuan 3D 2.0 Community License.
  - הטקסט המלא שמור כאן בקובץ `2026-12-15_tencent-hunyuan3d-2mini_LICENSE.txt`.
  - הוא הועתק ממאגר המודל tencent/Hunyuan3D-2mini ב-Hugging Face.
- **מגבלות:**
  - הרישיון לא חל באיחוד האירופי, בבריטניה ובדרום קוריאה.
  - מעל מיליון משתמשים פעילים בחודש צריך רישיון נפרד מ-Tencent.
- **פרסום:** הקבצים `hunyuan_LICENSE.txt` ו-`hunyuan_THIRD_PARTY_NOTICE.txt` מתפרסמים יחד עם החבילה ב-release `hunyuan-mini-v1`.

## Stable Fast 3D (Stability AI)
- **רישיון:** Stability AI Community License. זה הקובץ LICENSE.md שבמאגר stabilityai/stable-fast-3d ב-Hugging Face.
- **תנאים:**
  - השימוש חינמי עד הכנסה שנתית של מיליון דולר.
  - צריך להירשם אצל Stability AI ולהציג "Powered by Stability AI".
- **פרסום:** קבצי הרישיון `sf3d_LICENSE.md` ו-`sf3d_NOTICE.txt` מתפרסמים יחד עם החבילה.

## החלטה
אף אחד מהשניים אינו MIT, Apache, BSD או OFL, ולכן הם מחוץ לכלל הרגיל של הפרויקט.

ב-2026-12-15 בעל הפרויקט אישר בכתב, בצ'אט, שני דברים:
- להעתיק את חבילת Hunyuan3D-2mini למאגר הציבורי makeo3d-public, יחד עם קבצי הרישיון.
- להכין את כל המודלים.

החבילות יוצאות רק כגרסה ניסיונית מוקדמת (prerelease), והעדכון שבתוך האפליקציה לא מציע אותן.

לפני שימוש מסחרי או הפצה בחנות צריך לבדוק שוב את התנאים, ובמיוחד את המגבלה האזורית של Hunyuan.

## רכיב משותף
אי אפשר לשתף את מקודד התמונה עם TripoSG:
- **Hunyuan3D-2mini:** משתמש ב-DINOv2 giant, עם 40 שכבות ברוחב 1536.
- **TripoSG:** משתמש ב-DINOv2 large, עם 24 שכבות ברוחב 1024.

כלומר אלה רשתות שונות, עם משקלים שונים.
