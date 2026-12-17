# Sculpzy Lab: כל מה שצריך לדעת כדי להמשיך (קובץ ידע לסשן הבא)

> סשן חדש של Claude: קרא את הקובץ הזה לפני כל דבר אחר. הוא מרכז את כל מה שנעשה ונאמר בעבודה על Sculpzy Lab עד 2026-12-16.
> כללי העבודה הכלליים של הריפו נמצאים ב-`CLAUDE.md` וב-`docs/HANDOFF.md`, והם חלים גם כאן, חוץ ממה שכתוב כאן אחרת.

## 1. מה זה ולמה

- **המטרה של המשתמש (ישראל):** אפליקציה **מתחרה ל-Tripo**. היא בנויה על הקוד של Sculpzy, אבל מריצה מודלים פתוחים של יצרנים אחרים, ובודקת אם הם רצים על ה-NPU של הטלפון.
- **הטלפון:** Galaxy S25 Ultra, שבב Snapdragon 8 Elite (SM8750), עם NPU מסוג Hexagon HTP.
- **הקוד:** ריפו פרטי `israel0548502744-blip/Makeo3D`, בענף `sculpzy-model-swap`. הענף יצא מ-`ccr-755aee2e-0wbwnj` (build 113) ולא מוזג. אין PR, ולא דוחפים ל-main או לענף הראשי.
- **אפליקציה נפרדת:**
  - בניות github מהענף הזה הן `com.triposr.mobile.lab`, בשם "Sculpzy Lab" (`BuildConfig.LAB`). הן מותקנות לצד Sculpzy ולא במקומה.
  - בדיקת העדכונים בתוך האפליקציה כבויה בהן.
  - כל בנייה יוצאת כ-prerelease ב-`makeo3d-public`.
- **Clayra (מ-2026-12-16, 22:35Z):** המשתמש ביקש שהאפליקציה תהיה נפרדת באמת: חתימה אחרת, שם שאנחנו ממציאים ותמונה אחרת. מקומיט ed0b0ab:
  - `applicationId` של flavor github הוא `com.clayra.app` (במקום `com.triposr.mobile.lab`), וה-namespace בקוד נשאר `com.triposr.mobile`.
  - חתימה: `android/keystore/clayra.jks` (סיסמה וכינוי `clayra`), מפתח בדיקה ציבורי כמו `triposr.jks`, אבל אחר ממנו. לעולם לא לחנות.
  - שם: `APP_NAME` ב-`Services.kt` (Clayra ב-LAB, Sculpzy ב-play) בכל מקום שהמשתמש רואה, ו-`app_name` ב-`app/src/github/res/values/strings.xml`.
  - אייקון ולוגו: `app/src/github/res/drawable/` (גוש חימר עם פאות, כתום-טרקוטה). תצוגה מקדימה: `/mnt/project-files/sculpzy-lab/clayra-icon.png`.
  - `stress.sh` מריץ את `com.clayra.app`. Sculpzy Lab 124 שמותקנת לא תתעדכן ל-Clayra: זו אפליקציה אחרת.
  - המשתמש מתכנן בהמשך שתי אפליקציות: אישית עם כל המודלים, ולמכירה רק עם מודלים שמותרים מסחרית.
- **החלטת המשתמש מ-2026-12-16:** TripoSR ו-TripoSG **לא** נמצאים ב-Lab. הם המוצר של Tripo, וזו אפליקציה שמתחרה בו. ב-Lab יש רק את המודלים המתחרים, עם משבצת לכל אחד. הקוד שלהם נשאר בענף, כי Sculpzy הרגילה צריכה אותו. ב-Lab הוא פשוט לא מוצג (`Generator.inThisApp`).

## 2. המודלים

| מודל | יצרן | מצב | רישיון |
|---|---|---|---|
| **Hunyuan3D-2mini** | Tencent | החבילה בנויה, עם תיקון ההתאמה לקוד המקורי. כל 11 החלקים נמצאים ב-makeo3d-public (`hunyuan-mini-v1`). רשת הייחוס על המעבד מוציאה צורה נקייה. **לא נמדד בטלפון.** | Tencent Hunyuan 3D 2.0 Community License. לא חל באיחוד האירופי, בבריטניה ובדרום קוריאה. מעל מיליון משתמשים בחודש צריך רישיון נפרד. |
| **Stable Fast 3D (SF3D)** | Stability AI | הקוד מוכן: ייצוא, קומפילציה ל-NPU ומריץ שרשרת באפליקציה. **אין משקלים**, כי צריך לאשר את הרישיון ב-Hugging Face ולשים את הסוד `HF_TOKEN`. בדיקה עם משקלים אקראיים קומפלה את כל 8 הגרפים ל-NPU. | Stability AI Community License. חינם עד הכנסה של מיליון דולר בשנה, וצריך הרשמה וקרדיט "Powered by Stability AI". |
| TripoSR, TripoSG | Tripo/VAST | **לא ב-Lab.** הם נשארו ב-Sculpzy הרגילה, ומשמשים קנה מידה להשוואה: TripoSR כ-5 שניות (מהיר) ו-17 שניות (MAX), TripoSG כ-95 שניות. | MIT |

- המשתמש אישר ב-2026-12-15 לפרסם את שתי החבילות למרות שהרישיונות שלהן אינם MIT/Apache/BSD. הן מתפרסמות יחד עם קבצי הרישיון שלהן. זה חריג לכלל הרישיונות שב-`CLAUDE.md`, ונכון לענף הזה בלבד.
- ראיות הרישיון נמצאות ב-`docs/legal-evidence/2026-12-15_*`.
- מודלים אחרים שנבדקו ונפסלו מפורטים ב-`docs/legal-evidence/2026-12-15_competitor-models.md`.
- Neodragon ו-MobileWan שייכים לערוץ אחר ולא לעבודה הזו.

## 3. חבילת ה-NPU ושיטת החלוקה לחלקים

- **ריצה על המכשיר:** ONNX Runtime 1.29.0 עם `onnxruntime-android-qnn` ו-QNN runtime 2.51.0, דרך QNN Execution Provider.
- **הקומפילציה ל-NPU נעשית מראש ב-CI ולא בטלפון.** כל חלק יוצא כזוג קבצים, `X_sm8750_ctx.onnx` ו-`X_sm8750_ctx_qnn.bin` (context binary). כך הטלפון לא מקמפל כלום, והטעינה מהירה.
- **החלוקה לחלקים:** כמו ב-TripoSG, רשת גדולה מחולקת לכמה גרפים, וכל אחד מהם נכנס בזיכרון של ה-HTP:
  - TripoSG: 7 חלקי DiT.
  - Hunyuan: DINOv2-giant ב-5 חלקים, DiT ב-4 חלקים (int8 w8a16), ו-VAE ב-2 חלקים (kv, query). בסך הכל 11 גרפים.
  - SF3D: 8 גרפים, עם `encoder_parts` ב-`sf3d_config.json`.
- **תמיד מצמידים `onnxruntime==1.29.0` בייצוא.** `onnxruntime-qnn` 2.7.0 מושך ORT 1.32, שכותב IR 14, ו-ORT 1.29 בטלפון לא פותח אותו.
- **מדריכים:** מדריך כללי למודל חדש ב-`docs/NPU_NEW_MODELS.md`. בדיקת אופרטורים ב-`convert/npu_op_probe.py`. קומפילציה ב-`convert/compile_npu.py`.
- **בקוד:**
  - `NpuPack.chip()` מחזיר את השבב לכל Snapdragon בטבלה (`SocTable` ב-`DeviceProfile.kt`, עם Hexagon ו-soc_model של QNN). `NpuPack.packChip(model)` מחזיר שבב רק כשיש לו חבילה.
  - **פרופיל מכשיר:** `DeviceProfile.kt` (לוגיקה נקייה, נבדקת ב-JVM ב-`DeviceProfileTest`) ו-`DeviceReader.kt` (קורא מהטלפון). אילו שבבים יש להם חבילה לכל מודל: רק במפה `NpuPacks.BY_MODEL`. כשמפרסמים חבילה לשבב חדש, מוסיפים אותו שם וזהו.
  - הפרופיל קובע לכל מודל: האם מוצע ולמה לא (משפט בעברית), אילו רמות פירוט נכנסות בזיכרון, גודל טקסטורה, מקסימום משולשים, ובדיקה לפני התחלה (RAM, זיכרון האפליקציה, אחסון). רואים הכל במסך הדוחות ובדוח המלא.
  - `SgEngine` מריץ את מודלי הדיפוזיה (TripoSG ו-Hunyuan) לפי הקובץ `*_config.json` של החבילה.
  - `TripoEngine.encodeParts()` מריץ את השרשרת של SF3D.

## 4. Hunyuan3D-2mini: פרטים והתיקון

- **ייצוא:** `convert/export_hunyuan_mini.py`, קוונטיזציה ב-`convert/quantize_hunyuan_mini.py`, והמודל עצמו (כתיבה מחדש שלנו) ב-`convert/hn_model.py`. ה-workflow הוא `build-hunyuan-mini.yml`.
- **החבילה:** קבצי `hn_*`, וההגדרות ב-`hn_config.json`. ה-release הוא `hunyuan-mini-v1`, בריפו הפרטי ובעותק בציבורי.
- **איך הוא רץ:**
  - הכוונה (CFG): הענף "בלי תמונה" מקבל cond של אפסים.
  - הזמן רץ מ-0 ל-1: `sigmas = linspace(0,1,n)` ואחריו 1, ובכל צעד `lat += (s[i+1]-s[i])*v`. הצעד האחרון לא רץ.
  - בין חלקי ה-DiT עוברים img/txt/vec, ופלט בשם n נכנס לקלט `n_in`.
- **הבאג שתוקן ב-2026-12-16:**
  - הקוד המקורי של Tencent קורא ל-`timestep_embedding(t, 256, self.time_factor)`, ולכן הערך 1000 נכנס למקום של `max_period`. בסיס התדרים הוא 1000 ולא 10000, והמשקלים אומנו כך.
  - התיקון: `hn_model.TIME_MAX_PERIOD = 1000`, `time_embedding.max_period` ב-`hn_config.json`, והאפליקציה קוראת את השדה הזה (`SgEngine`, ברירת מחדל 10000 בשביל TripoSG).
  - איך נמצא: `convert/hn_official_check.py` (`hunyuan-official-check.yml`) השווה מול הקוד המקורי. כל החלקים יצאו זהים חוץ מה-denoiser (cosine 0.986). אחר כך `convert/hn_layer_check.py` (`hunyuan-layer-check.yml`) השווה בלוק אחרי בלוק, ורק ה-time embedding יצא שונה (cosine 0.16).
  - התוצאה: רשת הייחוס על המעבד (30 צעדים) מוציאה דינוזאור נקי שתואם לתמונה. התמונה נמצאת ב-`/mnt/project-files/sculpzy-lab/hunyuan-reference-after-fix.png` בתיקיית הפרויקט.
- **בנייה מחדש של חלק מהחלקים:** dispatch של `build-hunyuan-mini.yml` עם `parts`, למשל `["config,vae","dit0"]`, ועם `reference_steps` (0 מדלג על רשת הייחוס). שתי וריאנטות נוספות נתמכות: `-fast` (`hunyuan-mini-fast-v1`) ו-`-turbo` (`hunyuan-mini-turbo-v1`).

## 5. Stable Fast 3D

- **קוד:** הייצוא ב-`convert/export_sf3d.py`, ה-workflow הוא `build-sf3d.yml`, וה-release יהיה `sf3d-v1`.
- **בלי `HF_TOKEN`** רץ רק smoke test (`smoke_test: true`, משקלים אקראיים, בלי release).
- **מה צריך מהמשתמש:**
  - לאשר את הרישיון של `stabilityai/stable-fast-3d` ב-Hugging Face.
  - להוסיף בריפו Makeo3D סוד בשם `HF_TOKEN` (Settings › Secrets and variables › Actions).
  - **לעולם לא לבקש את הטוקן בצ'אט.**
- **מצב ב-2026-12-16 22:51Z:** המשתמש הוסיף `HF_TOKEN`. ריצה 49918122028 הצליחה עם המשקלים האמיתיים: כל השרשרת ב-ONNX מול הקוד הרשמי בהפרש יחסי 2.3e-06, וכל 12 הגרפים הודרו ל-SM8750 (`sf3d_npu_report.txt` ב-release). `sf3d-v1` נמצא בריפו הפרטי, ונוסף ל-`public_packs.txt`. ההעתקה לציבורי (ריצה 49925312660) לא התחילה בגלל חיוב ב-GitHub (סעיף 9). באפליקציה ההורדה היא בערך 2.3 GB. עוד לא רץ בטלפון.
- **אחרי זה:** מריצים את `build-sf3d.yml`, מוסיפים `sf3d-v1` ל-`.github/qa/public_packs.txt`, ודוחפים. ההעתקה לציבורי רצה מעצמה. בלי בנייה חדשה של האפליקציה, המשבצת של SF3D תציג את כפתור ההורדה במקום ההערה.

## 6. האפליקציה: איפה מה

- **`Services.kt` › `Generator`:**
  - יש בו TRIPOSR, TRIPOSG, HUNYUAN_MINI ו-SF3D.
  - `inThisApp` מסתיר ב-Lab את TripoSR ואת TripoSG.
  - `unavailableReason()` מחזיר את הסיבה שהטלפון לא יכול להריץ מודל (אין NPU, או אזור שהרישיון לא מכסה).
  - `Settings.generator()` ב-Lab חוזר למודל מותקן מהרשימה, או ל-Hunyuan.
- **`ui/EnginePicker.kt`:** משבצת לכל מודל, עם גודל, הורדה, מחיקה ורישיון. כשהמשקלים לא פורסמו בכלל מופיעה הערה בכתום: "עוד לא השגנו את המשקלים של המודל הזה…". כשהטלפון לא מתאים מופיעה הסיבה.
- **`ui/Home.kt` › `LabModelsCard`:** במסך הבית של Lab יש כרטיס "המודלים" שמוביל למסך המודלים ואומר איזה מודל בשימוש.
- **`ui/HubScreens.kt` › `ModelsScreen`:** ב-Lab אין את ההמלצה, את חלקי TripoSR ו-TripoSG ואת בדיקת המעבדים. בדיקת המעבדים מריצה את הגרפים של TripoSR, וכל מודל ב-Lab בודק NPU בעצמו כשהוא רץ.
- **מדידה:** כל ריצה נרשמת ב-`Engines.record()`: המנוע, המעבד שרץ בפועל, הזמן של כל שלב ומספר המשולשים. הרישום מופיע בדוח המלא ובמסך הבדיקות, תחת "השוואת מודלים".
- **הסרת רקע:** u2netp נמצא בתוך ה-APK, ולכן Hunyuan לא צריך את חבילת TripoSR.
- **אמולטור:** ה-AAR של QNN בנוי ל-arm64 בלבד, ולכן אף מנוע לא רץ באמולטור x86_64 של ה-CI. הבדיקות שם הן של הממשק והיציבות, לא של מהירות.

## 7. CI ו-workflows

| workflow | מה הוא עושה | קלטים |
|---|---|---|
| `build-apk.yml` | נבנה בכל push ומפרסם `apk-N` ב-makeo3d-public | – |
| `stress-test.yml` | אמולטור: פרויקטים ו-monkey, ועם `models` גם ריצה לכל מנוע | `models` (למשל `hunyuan_mini,sf3d`), או `[stress:...]` בהודעת הקומיט |
| `ui-screenshots.yml` | צילומי מסכים לענף `ui-screenshots` | – |
| `crafts-qa.yml` | בדיקת מוצרי ההדפסה | – |
| `build-hunyuan-mini.yml` | חבילת Hunyuan | `variant`, `quantize`, `vae`, `reference_steps`, `parts` |
| `build-sf3d.yml` | חבילת SF3D | `smoke_test` |
| `hunyuan-official-check.yml`, `hunyuan-layer-check.yml` | השוואה מול הקוד המקורי של Tencent | – |
| `publish-packs-public.yml` | מעתיק releases לציבורי לפי `.github/qa/public_packs.txt` | `tag`. שורה `<tag> <prefix>,<prefix>` מעתיקה מחדש קבצים בגודל זהה |

**לקחים מהסביבה:**
- `gh` עובד רק דרך `gh api` (REST). GraphQL ו-`gh pr`/`gh run` חסומים. dispatch עובד עם `gh api -X POST .../actions/workflows/<file>/dispatches`. נכס של release מורידים עם `-H "Accept: application/octet-stream" repos/.../releases/assets/<id>`.
- מכסת ה-artifacts של החשבון מלאה, ולכן workflows לא יכולים להעלות artifacts. תוצאות הולכות לענפים או ל-releases.
- מהסשן הזה אין גישה ל-huggingface.co ול-download.pytorch.org, ולכן אין torch מקומי. כל ההמרות רצות ב-CI.
- swap גדול מדי על /mnt ממלא את הדיסק ב-runner. קודם מפנים מקום, ואחר כך מחשבים את גודל ה-swap.
- הורדת תמונות כיול מה-contents API של GitHub נכשלה פעם אחת (dit0). הרצה חוזרת פתרה את זה.
- `stress.sh` מסיים תמיד עם קוד 0, ולכן "success" של ה-workflow לא אומר שהבדיקה עברה. התשובה נמצאת בשורה `RESULT:` בלוג או ב-`summary.txt`.
- בענף הזה, ב-monkey באמולטור, יש ANR בחלק מהסבבים. ה-main thread מחכה ל-RenderThread (`HardwareRenderer.setStopped`) כשהאפליקציה יוצאת לרקע. כך היה כבר ב-apk-122 (סבב אחד ב-a7d93ae, חמישה ב-68f3014, באותו קוד אפליקציה). בענף הראשי זה לא קורה. הסיבה עוד לא נמצאה.

## 8. בניות וקישורים

| בנייה | מה בה |
|---|---|
| apk-119 | החלפת מודל ומריץ השרשרת של SF3D |
| apk-121 | אפליקציה נפרדת, Sculpzy Lab |
| apk-122 | Hunyuan עם תיקון ה-time embedding. עדיין כולל את TripoSR ו-TripoSG |
| apk-123 | המעבר לאפליקציה עם המודלים המתחרים בלבד (גרסת ביניים) |
| apk-124 | **רק המודלים המתחרים**: משבצת לכל מודל, והערה כשאין משקלים. מסך הבית מוביל למודלים. כל הבדיקות עברו, כולל בדיקת העומס. |
| (ed0b0ab) | **Clayra**: מזהה, חתימה, שם ואייקון משלה. לא נבנתה עדיין: GitHub לא התחיל אף ריצה (חיוב) |

קישור להורדה: `https://github.com/israel0548502744-blip/makeo3d-public/releases/download/apk-N/Makeo3D.apk`

## 9. צעדים פתוחים

1. **בדיקה בטלפון (המשתמש):** להתקין את הבנייה האחרונה, להוריד את Hunyuan במסך המודלים, ליצור מאותה תמונה, ולשלוח את הזמן וצילום מסך. הזמן מופיע גם בדוח.
2. **השוואת מהירות מול TripoSR ו-TripoSG:** ב-Lab הם כבר לא נמצאים, ולכן משווים בין שתי האפליקציות. יוצרים מאותה תמונה ב-Sculpzy הרגילה (TripoSR ו-TripoSG) וב-Sculpzy Lab (Hunyuan), ומשווים את השורות של `Engines.record` בדוח של כל אחת, כולל המעבד שרץ בפועל.
3. **חיוב ב-GitHub (המשתמש):** מ-2026-12-16 22:43Z אף job חדש לא מתחיל ("recent account payments have failed or your spending limit needs to be increased"). אחרי שהמשתמש מתקן: `rerun-failed-jobs` לריצות 49923903231 (APK), 49923902833 (עומס), 49923902700 (צילומי מסך), 49923902983 (הדפסה), 49925312660 (העתקת SF3D לציבורי).
4. **SF3D:** אחרי ההעתקה לבדוק בטלפון (סעיף 5).
5. **רישיונות לפני חנות:** Hunyuan לא חל באיחוד האירופי, בבריטניה ובקוריאה, ולכן צריך חסימה לפי אזור (`Region`). SF3D דורש קרדיט ורישום.

## 10. איך עובדים עם המשתמש

- **עונים תמיד בעברית**, קצר וברור.
- **לא אומרים שמשהו עובד בלי בדיקה אמיתית:** ריצת CI, צילום מסך או דיווח מהטלפון.
- **סודות** נכנסים רק ל-GitHub Secrets, ולעולם לא מבקשים אותם בצ'אט.
- **לא מריצים סוכנים במקביל** אלא אם המשתמש ביקש.
- **ElevenLabs ו-vidIQ:** שואלים לפני שימוש.
- **אחרי כל שינוי באפליקציה:** מחכים ל-CI ושולחים קישור ל-APK.
- **אין שמות של מודלים בהודעות קומיט.**
- **המשתמש רוצה סשן אחד שיודע הכל.** הקובץ הזה הוא הבסיס של אותו סשן, ולכן מעדכנים אותו אחרי כל אבן דרך.
