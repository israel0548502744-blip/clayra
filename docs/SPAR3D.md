# SPAR3D על ה-NPU (engine id `spar3d`)

נכתב ב-19.12.2026, בענף `spar3d`. מה שכתוב כאן כ"נבדק" נבדק בפועל; מה שלא נבדק כתוב במפורש.

## מה זה

SPAR3D (Stable Point-Aware 3D) של Stability AI הוא היורש של SF3D, באותו רישיון (Stability AI Community License).
המודל הראשי שלו הוא **בדיוק** המודל של SF3D (אותם קבצי קוד), ועוד שני חלקים:

1. **דיפוזיה של ענן נקודות** (בסגנון Point-E): מהתמונה הוא מצייר ענן של 512 נקודות צבעוניות של כל האובייקט, כולל הצד האחורי.
   64 צעדי DDIM, עם classifier-free guidance ‏3 (כל צעד = שתי קריאות לרשת: עם התמונה ובלי).
2. **טוקנייזר של נקודות**: 512 הטוקנים של הענן נוספים אחרי טוקני התמונה, וה-transformer של SF3D קורא את שניהם.

מזה מגיע הצד האחורי הטוב יותר של SPAR3D.

## חיפוש המרה קיימת (לפני ההמרה)

לא נמצאה המרה לטלפון (ONNX / QNN / TFLite / CoreML / ExecuTorch):
- Hugging Face, חיפוש "spar3d": ‏`zimengxiong/Modelr-SPAR3D` (עותק safetensors רגיל), ‏`valorsicstudio/SPAR3D-INT8` (‏2.9 GB safetensors ב-int8, בלי כרטיס ובלי רישיון; לא פורמט לטלפון).
- `jc-builds/sf3d-ios` הוא SF3D בלבד.
- חיפוש קוד ב-GitHub: רק העתקים של הקוד הרשמי.

## הגרפים (`convert/export_spar3d.py`)

| קובץ | קלט → פלט | הערה |
|---|---|---|
| `spar3d_pdiff_image.onnx` | `image [1,3,512,512]` → `cond [1,Nc,W]` | DINOv2 של הדיפוזיה + `cond_embed` של ה-denoiser. המצלמה אפויה בפנים |
| `spar3d_uncond.bin` | float32 `[1,Nc,W]` | `cond_embed(zeros)`: הענף בלי התמונה |
| `spar3d_denoiser.onnx` או `spar3d_denoiser{k}.onnx` | `x_norm [1,6,512]`, `t_freq [1,W]`, `cond` → `eps [1,6,512]` | Point-E transformer. מפוצל לחלקים של בלוקים שלמים, עד ~210M פרמטרים לחלק (כמו TripoSG) |
| `spar3d_points.onnx` | `pc [1,512,6]` → `pc_tokens` | |
| `spar3d_image.onnx` | `image`, `pc_tokens` → `cross_tokens`, `latent` | DINOv2 של המודל הראשי + חיבור טוקני הנקודות |
| `spar3d_triplane0.bin` | | כמו SF3D |
| `spar3d_block{i}_latent.onnx`, `spar3d_block{i}_triplane.onnx` | | כמו SF3D, אבל הקלט השלישי נקרא `cross_tokens` |
| `spar3d_post.onnx`, `spar3d_decoder.onnx`, `spar3d_head.onnx` | | כמו SF3D |
| `spar3d_config.json` | | סדר החלקים, לוח הזמנים של הדיפוזיה, הקבועים, ספי הצפיפות וכו' |

כל הצורות קבועות, batch 1. אין sin/cos בגרף: `t_freq` מחושב באפליקציה ב-fp32.

## מה האפליקציה צריכה לעשות (הלולאה של הדיפוזיה)

הכל כתוב גם ב-`spar3d_config.json` תחת `point_diffusion.note`, והמימוש המדויק (ב-numpy) הוא `run_pdiff_numpy()` ב-`export_spar3d.py`.

1. `cond = pdiff_image(image)`; ‏`uncond` מהקובץ.
2. `x` = רעש נורמלי `[1,6,512]`.
3. לכל `i` מ-`steps-1` עד 0 (ב-config האמיתי `steps` = 32, כלומר 64 קריאות):
   - `t = timestep_map[i]`; ‏`t_freq = [cos(t·f_j), sin(t·f_j)]`, ‏`f_j = exp(-ln(10000)·j/(W/2))`.
   - `x_norm = x / std(x)` (סטיית תקן לא מוטה, על כל 3072 הערכים).
   - `eps = eps_u + g·(eps_c − eps_u)`, כאשר `eps_c` עם `cond` ו-`eps_u` עם `uncond` (שתי קריאות).
   - `x0 = sqrt(1/a)·x − sqrt(1/a − 1)·eps`, חיתוך (`clip`), ‏`eps = (sqrt(1/a)·x − x0)/sqrt(1/a − 1)`, ‏`x = x0·sqrt(ap) + sqrt(1−ap)·eps`.
4. בסוף: `(x0 − bias)/scale` לכל ערוץ, מסובב ל-`[512,6]`, מרכזים את ה-xyz לפי ה-bounding box ומחלקים בצלע הארוכה.
5. הענן נכנס ל-`spar3d_points.onnx`, ומשם השרשרת של SF3D כרגיל (עם `cross_tokens` במקום `image_tokens`).

הכנת התמונה: כמו SF3D, אבל `foreground_ratio` הוא **1.3** (ברירת המחדל של `run.py` הרשמי; הטקסט שם אומר 0.85 בטעות).

## מה נבדק

- **מודל קטן עם משקלים אקראיים** (אותו מבנה, מקומית וב-CI): כל גרף ONNX מול PyTorch: שגיאה יחסית ‎≤1e-6. כל הדיפוזיה (64 צעדים, guidance) בגרפי ONNX עם הלולאה של האפליקציה מול ה-sampler הרשמי: הפרש מקסימלי 6e-6. ה-scene codes מול `get_scene_codes` הרשמי: ‏4e-7.
- **ה-denoiser הקטן קומפל ל-SM8750 ורץ בסימולטור של ה-HTP**: שגיאה יחסית 1.2e-3, cosine 1.0.

- **המשקלים האמיתיים** (ריצה 50509906535, 19.12, ‏release ‏`spar3d-v1`):
  - ההגדרות האמיתיות: 1578M פרמטרים, **32 צעדים** (לא 64), guidance ‏3, ‏`scale_factor` ‏9.0, סף צפיפות 9.5, רדיוס 0.87.
  - על `pot.png` מהדוגמאות הרשמיות (קומקום): ענן הנקודות מול המקור, הפרש מקסימלי 1.05e-5; ה-scene codes ‏9e-7; הצורה: 18158 קודקודים בשתיהן, IoU ‏1.000000 (זהה לגמרי). תמונה: `spar3d_check.png` ב-release.
  - `horse-statue.png` נבנה טוב (`spar3d_horse-statue.png`).
  - זמני מחשב (4 ליבות, fp32, לא טלפון): הדיפוזיה 380 שניות, השחזור 105, הצורה 54.
- **הספל של המשתמש** (הקבצים מה-release, fp32 על CPU, עם הלולאה של האפליקציה; לא הועלה למאגר כי הוא ציבורי): הפה פתוח ורואים את החלל בפנים, התחתית סגורה, והידית בצורת לב קיימת. המודל עדיין יוצא מוטה, כמו ב-SF3D (`Upright` באפליקציה מטפל בזה). 21812 קודקודים. ב-SF3D אותו ספל יצא עם פה סגור.
- **NPU ‏SM8750:** כל 16 הגרפים קומפלו. בסך הכל כ-3.4 GB של קבצים מקומפלים (‏`pdiff_image` ‏632 MB, ‏`image` ‏643, ‏`post` ‏523, שני חלקי ה-denoiser ‏325+313, ‏`points` ‏100, ‏4×173 + 4×52 לבלוקים), ועוד `triplane0` ‏113 MB ו-tets ‏54 MB.
- **סימולטור, ה-denoiser האמיתי מול CPU:** ב-t=999 שגיאה 0.3% (cosine 0.999999); ב-t=20 שגיאה 4.2% (cosine 0.9986). הצעדים המאוחרים פחות מדויקים ב-fp16.

## מה עוד לא נבדק

- טלפון אמיתי: זמן, זיכרון (1002).
- כל 32 הצעדים על ה-NPU ב-fp16 (לא הורץ בסימולטור: כ-18 דקות לקריאה). אם הענן יוצא שונה, אפשר להריץ את הצעדים האחרונים, או את כל ה-denoiser, על ה-CPU/GPU.
- שבבים אחרים (8 Gen 3 / 8 Gen 2): לא קומפל עדיין. מוסיפים ל-`CHIPS` ב-workflow.

## להריץ את הבנייה האמיתית

1. בחשבון Hugging Face: לאשר את הרישיון של `stabilityai/stable-point-aware-3d` (נפרד מ-SF3D).
2. במאגר הזה: סוד Actions בשם `HF_TOKEN`.
3. לדחוף שינוי לענף `spar3d` (או להריץ שוב את "SPAR3D for the NPU"). ה-release ‏`spar3d-v1` נוצר עם הגרפים, הקבצים המקומפלים, הבדיקות והרישיון.
