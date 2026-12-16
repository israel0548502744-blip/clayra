# איך מכניסים מודל חדש ל-NPU של הטלפון

המסמך מסביר איך TripoSR ו-TripoSG רצים היום על ה-NPU של ה-Galaxy S25 Ultra (שבב SM8750, Snapdragon 8 Elite),
אילו פעולות (ops) ה-NPU מקבל, ומה צריך לעשות כדי להעביר אליו מודל חדש: Hunyuan3D-2mini (`hunyuan_mini`) או Stable Fast 3D (`sf3d`).

נכתב ב-15.12.2026. כל מה שכתוב כאן כ"נבדק" נבדק בפועל, בקומפילציה אמיתית ובסימולטור (פרטים בסעיף 3).
אין כאן בדיקה על הטלפון עצמו. זיכרון (שגיאה 1002) ומהירות רואים רק בטלפון.

---

## 1. בקיצור

- ה-NPU מריץ רק **קובץ שקומפל מראש** ("context binary"). את הקומפילציה עושים בשרת ה-CI (מחשב x86 רגיל), לא בטלפון.
- כל הפעולות בגרף חייבות לעבור ל-NPU. אם פעולה אחת לא נתמכת, הקומפילציה נכשלת בכוונה. כך לא קורה מצב שחלק רץ בשקט על ה-CPU.
- הצורות (shapes) חייבות להיות קבועות: אותו גודל קלט בכל הרצה.
- מודל גדול מחלקים לחלקים קטנים (TripoSG: 7 חלקים של DiT). אחרת אין מספיק זיכרון ל-NPU (שגיאה 1002).
- חישובי sin/cos עם תדר גבוה עושים באפליקציה ב-fp32, לא בגרף. ה-NPU עובד ב-fp16, ושם הם יוצאים שגויים (נמדדה שגיאה של 29%).
- GridSample (דגימת triplane) **כן** רץ על ה-NPU, גם היום ב-TripoSR. מותר רק במצב bilinear או nearest, ב-4D. אסור bicubic, ואסור 5D.

## 2. איך זה עובד היום

### גרסאות (חייבות להתאים)

| איפה | מה | גרסה |
|---|---|---|
| האפליקציה | `com.microsoft.onnxruntime:onnxruntime-android-qnn` | 1.29.0 |
| האפליקציה | `com.qualcomm.qti:qnn-runtime` (ספריות QNN) | 2.51.0 (QAIRT 2.51) |
| CI (קומפילציה) | `onnxruntime-qnn` (pip, תוסף ל-ORT) | 2.7.0 = QAIRT 2.51 |
| CI (קומפילציה) | `onnxruntime` (pip) | **1.29.0, חייב להיות נעוץ** |

**שני כללים שאסור לשבור:**
1. ספריות ה-QNN בטלפון צריכות להיות באותה גרסה כמו הקומפיילר, או חדשות ממנו. בקובץ המקומפל רשום `ep_sdk_version = v2.51.0`.
2. **onnxruntime ב-CI צריך להיות 1.29.0, כמו באפליקציה.** זה נבדק ב-15.12.2026: אם לא נועצים גרסה, pip מתקין 1.32. הגרסה הזו כותבת קובץ `_ctx.onnx` בגרסת IR 14, ו-ORT 1.29 של האפליקציה דוחה אותו: `Unsupported model IR version: 14, max supported IR version: 13`. עם 1.29.0 יוצא IR 13, וזה גם מה שיש היום בחבילה המפורסמת `models-v1`.
   - `compile-npu.yml` כבר נועץ את הגרסה.
   - `build-triposg.yml`, `triposg-eval.yml` ו-`triposg-probe.yml` עוד לא נועצים, ושם צריך להוסיף `onnxruntime==1.29.0` לפני הבנייה הבאה. לא שיניתי אותם, כי שינוי ב-`build-triposg.yml` מפעיל בנייה מלאה ויקרה.

### הקומפילציה (`convert/compile_npu.py`, ב-CI)

- רצה על `ubuntu-latest`, בלי טלפון. התוסף `onnxruntime-qnn` כולל את `libQnnHtp.so` של x86, שמכין את הגרף ל-HTP.
- אפשרויות ה-EP: `htp_arch=79`, `soc_model=69` (SM8750), `enable_htp_fp16_precision=1`, `htp_graph_finalization_optimization_mode=3`.
- אפשרויות הסשן:
  - `ep.context_enable=1`: לשמור את הקובץ המקומפל.
  - `ep.context_embed_mode=0`: ה-`.bin` יוצא קובץ נפרד ליד ה-`.onnx`.
  - `session.disable_cpu_ep_fallback=1`: להיכשל אם משהו נשאר ל-CPU.
- הפלט: `<שם>_sm8750_ctx.onnx` (קטן, צומת `EPContext` אחד) ו-`<שם>_sm8750_ctx_qnn.bin` (המודל המקומפל). שני הקבצים חייבים לשבת באותה תיקייה.
- למה לא בטלפון: קומפילציה של ה-encoder של TripoSR (1.6 GB) בטלפון לקחה דקות ארוכות ו-GB של RAM, ומערכת ההפעלה הרגה את האפליקציה.

### הטעינה באפליקציה

- `TripoEngine.qnnOptions(NPU)` מגדיר: `backend_path=libQnnHtp.so`, `htp_performance_mode=burst`, `enable_htp_fp16_precision=1`.
- ב-GPU: `libQnnGpu.so`, עם הקובץ הרגיל (לא מקומפל). כאן הקומפילציה קורית בטלפון.
- `NpuPack.chip()` מחזיר `sm8750` רק כש-`Build.SOC_MODEL` מתחיל ב-SM8750. בכל שבב אחר אין חבילת NPU.
- ב-`build.gradle.kts`, `useLegacyPackaging = true`: ספריות QNN נפרסות לדיסק, כדי שקבצי ה-skel של Hexagon יימצאו. הקבצים של V66/V68/V69 ו-`libQnnDsp*` לא נכנסים ל-APK.

### TripoSR (מהיר, עם צבע)

- **encoder:** תמונה `[1,3,512,512]` → triplane `[3,40,64,64]`. DINO ViT-B/16 ועוד transformer של 16 שכבות. בלי quantization: fp32 שרץ ב-fp16 על ה-NPU.
- **decoder:** triplane + נקודות `[32768,3]` (גודל קבוע, `CHUNK`; את השארית ממלאים באפסים) → `density_logit [32768,1]` ו-`color [32768,3]`. GridSample ו-MLP קטן.
  - ה-decoder מוציא density **לפני** `exp()`, והאפליקציה משווה מול `ln(threshold)`. ככה אין גלישה של fp16 (המקסימום שם הוא 65504).
- **GridSample היום רץ על ה-NPU.** נבדק: קימפלתי את `triposr_decoder.onnx` האמיתי מ-`models-v1` עם CPU fallback כבוי. יצא צומת `EPContext` אחד, IR 13, ‏0.8 MB, כמו בחבילה המפורסמת. בסימולטור, השגיאה של יציאת ה-GridSample הייתה 0.05 על ערכים עד 2.3 (רמת fp16). השגיאה ב-density הייתה 0.14%, וב-color ‏0.0005.

### TripoSG (צורה מדויקת)

- **הגרפים:** `sg_dino`, ‏`sg_dit0..6`, ‏`sg_vae_kv`, ‏`sg_vae_query` (`export_triposg.py`).
- **פיצול:** 21 בלוקים של DiT חולקו ל-7 חלקים של 3 בלוקים (כ-205M פרמטרים בכל חלק). חלקים של 7 בלוקים הפילו את ה-CI בזיכרון בזמן הקומפילציה.
  - ה-skip connections עוברים בין החלקים לפי שם.
- **batch 1:** חלק ב-batch 2 (עם ובלי התמונה ביחד) לא נטען בטלפון, שגיאת QNN 1002 (זיכרון). לכן `SG_BATCH=1`, ושני ענפי ה-guidance רצים אחד אחרי השני.
- **quantization (w8a16):** רק ה-DiT, ב-`quantize_triposg.py`.
  - משקלים uint8 לפי ערוץ, אקטיבציות uint16 (QDQ), עם `get_qnn_qdq_config` ו-`qnn_preprocess_model`.
  - הכיול נעשה על קלטים אמיתיים: 2 תמונות, 8 צעדים, שני ענפי ה-guidance.
  - באג של ORT (`CalibMaxIntermediateOutputs`) עקפנו באיסוף ערכים לכל דגימה בנפרד.
  - התוצאה: IoU של 99.4–99.7% מול float. החבילה `triposg-v4-int8`, בגודל 2.7 GB.
  - DINO וה-VAE נשארו float (fp16 על ה-NPU).
- **צורות קבועות:** `QUERY_CHUNK=16384` נקודות לכל קריאה ל-`sg_vae_query`, ו-2048 טוקנים.
- **embeddings:** ה-timestep embedding ו-Fourier של הנקודות (עד ‎2^7) מחושבים באפליקציה ב-fp32, ונכנסים לגרף כקלט.
- **זיכרון** (`SgEngine`):
  - חלק נשמר טעון רק אם אחרי הטעינה נשארים לפחות `KEEP_FREE_MB=1600` MB פנויים.
  - כשיורדים מתחת ל-`MIN_FREE_MB=1300`, משחררים חלקים.
  - אם QNN נכשל בטעינה, `budget` קטן, וחלקים נטענים מחדש בכל צעד.
  - `loadTest()` כותב לדוח כמה חלקים נכנסים ביחד.

### נסיגה ל-GPU/CPU, ואיך יודעים מה באמת רץ

- `TripoEngine.load(chain)` מנסה לפי הסדר NPU → GPU → CPU (ה-CPU תמיד אחרון).
  - NPU נטען רק מהחבילה המקומפלת. אם היא לא מותקנת, הוא נכשל מיד.
- **הבדיקה הראשונה של המכשיר:** `Capabilities.probe` רץ בתהליך נפרד (`:probe`), כדי שקריסה של דרייבר לא תפיל את האפליקציה.
  - הוא בודק כל backend מול ה-CPU על ה-decoder האמיתי (סף 5%), ועם החבילה גם טוען ומריץ את ה-encoder.
  - התוצאה נשמרת לכל build, יחד עם "האם החבילה מותקנת".
- **מה באמת רץ:**
  - `encoderBackend` = ה-backend שבאמת הצליח לטעון. השורה "Sessions ready on X" נכתבת ליומן.
  - שים לב: `backend` מקבל את `chain.first()` גם אחרי נסיגה. השדה הנכון הוא `encoderBackend`.
- **קובץ מקומפל רץ על ה-NPU כולו או לא נטען בכלל:** הוא מכיל רק `EPContext`, אז אין בו פעולות שיכולות "לברוח" ל-CPU.
- **בדרך ה-GPU** אין `disable_cpu_ep_fallback`. פעולה שלא נתמכת עוברת שם בשקט ל-CPU, והאפליקציה לא יודעת על זה.
- **ב-TripoSG אין נסיגה:** רק NPU, ורק על SM8750.

## 3. אילו פעולות ה-NPU מקבל (נבדק)

**הכלי:** `convert/npu_op_probe.py`.
- הוא בונה גרף קטן לכל פעולה ומקמפל אותו בדיוק כמו `compile_npu.py`.
- אחר כך הוא בודק מה נשאר מחוץ ל-`EPContext`, כלומר מה היה רץ על ה-CPU.
- עם `--run` הוא גם מריץ את הגרף בסימולטור ה-HTP שמגיע עם `onnxruntime-qnn` למחשב x86, ומשווה מול ה-CPU. העמודה מראה את השגיאה המקסימלית חלקי הערך המקסימלי.
- הגרסאות: onnxruntime 1.29.0, ‏onnxruntime-qnn 2.7.0 (QAIRT 2.51), ‏`htp_arch=79`, ‏`soc_model=69`.

| פעולה (הגרף) | איפה רצה | שגיאה בסימולטור | הערה |
|---|---|---|---|
| LayerNormalization ‏`[1,2048,1024]` | NPU | 5e-4 | |
| RMSNorm מפורק (Mul/ReduceMean/Sqrt/Div) | NPU | 1e-3 | ככה torch.onnx מייצא ב-opset 17 |
| RMSNormalization (opset 23) | NPU | 6e-4 | ORT מפרק אותו לפני הקומפילציה |
| SimplifiedLayerNormalization (של ORT) | NPU | 6e-4 | |
| GELU מפורק (Erf), ‏Gelu (opset 20), ‏Gelu tanh | NPU | 1.1e-3 | |
| SiLU (Sigmoid·x) | NPU | 1e-3 | |
| attention: ‏`softmax(QKᵀ)V`, ‏16 ראשים × 2048 טוקנים | NPU | 2.9e-3 | המטריצה 2048×2048 עוברת |
| Attention (opset 23) | NPU | 2.8e-3 | |
| MatMul עם K=16384 | NPU | 5e-4 | K גדול לא בעיה |
| MatMul ‏`[2048,1024]×[1024,4096]` | NPU | 5e-4 | |
| **GridSample 4D, bilinear, zeros** (כמו TripoSR, ‏32768 נקודות, grid נבנה בגרף) | **NPU** | 1.5e-2 | רעש אקראי במשטח; ב-decoder האמיתי 0.14% |
| GridSample ‏opset 20 / border / ‏align_corners=1 | NPU | 1.3e-2 | |
| GridSample nearest | NPU | 1.29 | ב-1% מהנקודות fp16 מעגל לפיקסל השכן. עדיף bilinear |
| GridSample כשה-grid הוא קלט ישיר בגודל 32768 | NPU | **1.24** | שני משטחים שגויים בסימולטור, ראה מלכודת למטה |
| **GridSample bicubic** | **CPU** | – | לא נתמך: הגרף כולו ייכשל |
| **GridSample 5D (נפחי)** | **שגיאה** | – | הסשן לא נוצר בכלל (באג layout ב-ORT), גם כשמותר CPU |
| GridSample על triplane גדול ‏`3×40×384×384` | NPU | 9e-2 | חציון 0.015. ב-384 פיקסלים הקואורדינטה ב-fp16 מדויקת רק לכעשירית פיקסל |
| Einsum ‏`bhqd,bhkd->bhqk` | NPU | 4e-4 | |
| **Einsum ‏`bnd,de->bne`** | **CPU** | – | להחליף ב-MatMul לפני הייצוא |
| rotary (rotate-half: Split/Neg/Concat/Mul/Add) | NPU | 7e-4 | |
| RotaryEmbedding (opset 23) | NPU | 9e-4 | |
| **sin/cos של Fourier עד 128π** | NPU | **0.29** | שגוי ב-fp16: לחשב באפליקציה (כמו TripoSG) |
| ScatterND | NPU | 4e-4 | |
| TopK + Softmax (ניתוב MoE) | NPU | 1.9e-3 | |
| **NonZero (גודל פלט תלוי בנתונים)** | **CPU** | – | אסור |
| **קלט עם ממד דינמי** | **CPU** | – | לקבע צורה (`--shapes`) |
| ConvTranspose 2×, ‏DepthToSpace (pixel shuffle), ‏Resize bilinear | NPU | עד 2e-3 | |
| GroupNormalization (opset 21), ‏InstanceNorm | NPU | 6e-4 | |
| CumSum על 2048 | NPU | 1.7e-2 | הצטברות ב-fp16 מאבדת דיוק |

**מלכודת שנמצאה בסימולטור (GridSample):**
- ב-32768 נקודות, כשה-grid הוא **קלט ישיר** של הגרף (`[3,1,N,2]`), שני משטחים מתוך שלושה יצאו שגויים לגמרי.
- עד 16384 נקודות זה תקין, וגם עם `Unsqueeze` בתוך הגרף זה תקין. כך בדיוק בנוי ה-decoder של TripoSR, ולכן הוא תקין.
- לא ידוע אם זה קורה גם בטלפון. **כלל:** לבנות את ה-grid בתוך הגרף (מהנקודות), ולבדוק כל משטח בנפרד בסימולטור (`npu_op_probe.py --only gridsample_raw_grid_input --run`).

**מה אומרים המסמכים הרשמיים** ([ORT QNN EP](https://onnxruntime.ai/docs/execution-providers/QNN-ExecutionProvider.html)):
- "QNN EP does not support models with dynamic shapes". הבדיקה שלנו מסכימה.
- ברשימת הפעולות הנתמכות מופיעים GridSample, ‏LayerNormalization, ‏Gelu ו-TopK. Einsum, ‏ScatterND ו-NonZero לא מופיעים, אבל בגרסה הנוכחית Einsum (בחלק מהנוסחאות) ו-ScatterND כן עוברים.
- הרשימה מפגרת אחרי הקוד, ולכן סומכים על הבדיקה בפועל ולא על הרשימה.

## 4. NNAPI, ‏LiteRT ו-Qualcomm AI Hub

- **NNAPI** הוכרז כ-deprecated ב-Android 15 ([מדריך המעבר של Google](https://developer.android.com/ndk/guides/neuralnetworks/migration-guide)). לא משתמשים בו, ולא צריך.
- **LiteRT עם QNN delegate** (`qnn-litert-delegate` של Qualcomm, [עמוד LiteRT](https://developers.google.com/edge/litert/android/npu/qualcomm)): תומך ב-SM8750, ומתחת זה אותו QNN/HTP. הוא צריך מודל `.tflite` ולא ONNX.
  - הוא לא ייתן פעולות שאין ב-HTP. מעבר אליו אומר להחליף צינור עבודה שלם, וזה לא שווה את זה.
- **Qualcomm AI Hub** מקמפל ומודד על טלפונים אמיתיים בענן. דרוש חשבון והתחברות, ולכן זה מחוץ לעבודה כאן.
  - זה כן יכול לעזור בעתיד: מדידת זמן וזיכרון על S25 בלי הטלפון של המשתמש.

## 5. מתכון: להכניס מודל ONNX חדש ל-NPU

0. **רישיון קודם.** לפי `docs/LEGAL.md`, ‏SF3D נדחה בעבר (Stability Community License, עם תקרת הכנסה). Hunyuan3D-2mini הוא תחת Tencent Hunyuan Community License, שלא חל באיחוד האירופי, בבריטניה ובדרום קוריאה, ויש בו תקרת משתמשים. ניסוי טכני מותר, אבל לפני שמכניסים לאפליקציה צריך החלטה משפטית.
1. **לייצא ל-ONNX לפי הכללים:**
   - `torch.onnx.export(..., opset_version=17, dynamo=False, do_constant_folding=True)`.
   - **בלי `dynamic_axes`.** כל קלט בגודל קבוע. נקודות שואלים ב-chunk קבוע (16384 או 32768) וממלאים באפסים.
   - batch 1. classifier-free guidance מריצים כשתי קריאות.
   - מעל 2 GB: לשמור משקלים חיצוניים בשם `<file>.onnx.data` ליד ה-`.onnx` (כמו `export()` ב-`export_triposg.py`).
   - **להוציא מהגרף:**
     - sin/cos של timestep ושל Fourier (לחשב באפליקציה ב-fp32);
     - לולאת ה-sampler והסקדולר;
     - חילוץ פני השטח (marching cubes, ‏DMTet, ‏FlexiCubes). האפליקציה עושה SurfaceNets על גריד;
     - כל דבר עם גודל שתלוי בנתונים (NonZero, ‏ניתוב MoE דליל). MoE מייצאים כ"צפוף": כל המומחים רצים, ומכפילים במשקל של gate עם מסכה.
   - **להחליף:** Einsum ב-MatMul/Transpose, ‏bicubic ב-bilinear (רק אם האיכות נשמרת), ‏5D GridSample ב-triplane ‏4D.
   - **ערכים גדולים:** להוציא logits במקום `exp()`, ולבדוק עם `activation_ranges()` (ב-`export_triposg.py`) שאין אקטיבציה מעל כ-60000.
2. **לחלק לחלקים:** עד כ-200M פרמטרים לחלק (כ-0.8 GB ב-fp32). זה מה שעבר גם בקומפילציה ב-CI וגם בטעינה בטלפון. להעביר skips לפי שם, ולבדוק שהשרשור שווה למודל המקורי (כמו `verify_split`).
3. **לבדוק מול PyTorch על ה-CPU:** שגיאה יחסית מתחת ל-1e-3 (כמו `check()`).
4. **בדיקה מקומית או ב-CI, בלי טלפון:**
   ```
   pip install onnxruntime-qnn==2.7.0 onnxruntime==1.29.0 onnx
   python convert/compile_npu.py model.onnx out --allow-cpu      # מה נשאר ל-CPU?
   python convert/compile_npu.py model.onnx out                  # הקומפילציה האמיתית (נכשלת אם משהו נשאר)
   python convert/npu_op_probe.py --only gridsample_triposr --run
   ```
   השגיאות בסימולטור הן רמז בלבד. זמן וזיכרון רואים רק בטלפון.
5. **quantization (לא חובה):** כשהמשקלים גדולים מדי. w8a16 כמו `quantize_triposg.py`, עם כיול על קלטים אמיתיים מתוך ריצה אמיתית. בודקים IoU מול float.
6. **CI:**
   - מעלים את קבצי ה-ONNX ל-release במאגר הזה (למשל `hunyuan-mini-onnx`).
   - מעדכנים את `convert/npu_packs.json` (שמות קבצים, `shapes`, ‏`source`, ‏`publish`).
   - מריצים ביד את "Compile models for the NPU" (`compile-npu.yml`): ‏`model=hunyuan_mini`. קודם עם `check_only=true` (הרשימה של מה שנשאר ל-CPU מופיעה ב-Summary), ואז בלי.
   - הפלט נכנס ל-release ‏`<publish>`.
   - אפשר לתת `files`, ‏`shapes` ו-`source` בטופס, כדי לעקוף את הרשומה בקובץ.
7. **באפליקציה** (באחריות מי שעובד על קוד האפליקציה):
   - רשימת קבצים `<graph>_sm8750_ctx.onnx` ו-`<graph>_sm8750_ctx_qnn.bin`.
   - סשן עם `TripoEngine.qnnOptions(Backend.NPU)`.
   - בדיקת טעינה כמו `SgEngine.loadTest()`, ושמירת חלקים טעונים לפי RAM (`KEEP_FREE_MB`).
   - להעתיק את ה-release ל-makeo3d-public.
8. **בדיקה בטלפון:** דוח הטעינה (1002?), זמנים, ותוצאה מול הרצת CPU ב-CI.

**מלכודות ידועות (בקצרה):**
- onnxruntime לא נעוץ ב-CI ← IR 14, והאפליקציה לא טוענת.
- ממד דינמי ← הקומפילציה נכשלת. `--shapes` מתקן רק ממדים עם שם.
- `ep.context_file_path` כבר קיים ← ORT מסרב לדרוס. מקמפלים לתיקייה ריקה.
- batch 2 או חלק גדול ← 1002 בטלפון, גם אם הקומפילציה עברה.
- fp16: ‏sin/cos, ‏exp, ‏CumSum וסכומים ארוכים מאבדים דיוק.
- GridSample: רק 4D, ‏bilinear או nearest, וה-grid נבנה בתוך הגרף.
- triplane ברזולוציה גבוהה (384): הדגימה ב-fp16 פחות מדויקת (נמדד 9% על רעש). לבדוק על triplane אמיתי מול CPU.
- triplane גדול שנשלח בכל קריאה (למשל ‎3×40×384×384 fp32 = 70 MB) מועתק בכל chunk. כדאי פחות קריאות (chunk גדול), או לשקול את `enable_htp_shared_memory_allocator` של ה-QNN EP. לא נבדק.

## 6. מה כל חבילה צריכה לספק כדי שנוכל לקמפל אותה

שמות הקבצים הם אלה שב-`convert/npu_packs.json`. אם מי שמייצא בוחר שמות אחרים, מעדכנים שם.

### `hunyuan_mini` (Hunyuan3D-2mini, צורה בלבד, דומה ל-TripoSG)
- `hy_dino.onnx`: ‏`image [1,3,S,S]` → `cond [1,T,C]`. ‏S מתוך קונפיג ה-conditioner של המודל.
- `hy_dit0.onnx … hy_ditN.onnx`: חלקים של עד כ-200M פרמטרים. batch 1.
  - קלטים: latents ‏`[1,tokens,C]`, ‏timestep embedding מחושב בחוץ `[1,width]`, ‏cond, ו-skips לפי שם.
  - אם יש MoE, לייצא אותו צפוף (בלי NonZero).
- `hy_vae_kv.onnx`: ‏latents → kv (פעם אחת).
- `hy_vae_query.onnx`: ‏kv + נקודות **אחרי** Fourier embedding (מחושב באפליקציה) `[1,Q,D]` עם Q קבוע (16384) → logits ‏`[1,Q,1]`.
- `hy_config.json` בסגנון `sg_config.json`: סקדולר, guidance, נרמול תמונה, גדלים.
- אם יש ממדים דינמיים עם שם, להעביר `shapes`, למשל `hy_vae_query:points=1x16384x51`.

### `sf3d` (Stable Fast 3D, triplane, דומה ל-TripoSR)
- `sf3d_encoder.onnx`: תמונה (RGB, או RGBA אם המודל דורש) בגודל קבוע → triplane ‏`[3,C,H,W]`. הגדלים מתוך הקונפיג של המודל.
- `sf3d_decoder.onnx`: ‏triplane + נקודות `[CHUNK,3]` → density או SDF כ-logit (בלי `exp`), ו-albedo. אם צריך, גם הזזת קודקודים.
  - הדגימה ב-GridSample ‏4D ‏bilinear, עם ה-grid נבנה בתוך הגרף.
- **מחוץ לגרף:**
  - DMTet ו-FlexiCubes (האפליקציה משתמשת ב-SurfaceNets);
  - אפיית ה-UV (האפליקציה משתמשת ב-`TextureAtlas`);
  - מעריכי החומר והתאורה, אם אין בהם צורך.
- לבדוק את גודל ה-triplane. אם הוא גדול, להגדיל CHUNK כדי לצמצם העתקות.

---

## נספח א': התוצאות המלאות של `npu_op_probe.py --run` (onnxruntime 1.29.0)

(הטבלה נוצרה אוטומטית ב-15.12.2026, ב-x86 עם הסימולטור. השגיאה היא השגיאה המקסימלית חלקי הערך המקסימלי, על קלט אקראי.)

| case | where | ops left on CPU / error | compile s | simulator rel. error |
|---|---|---|---|---|
| layernorm | NPU |  | 0.5 | 5.11e-04 |
| rmsnorm_decomposed | NPU |  | 0.6 | 1.08e-03 |
| rmsnorm_op | NPU |  | 0.4 | 5.52e-04 |
| simplified_layernorm | NPU |  | 0.4 | 6.25e-04 |
| gelu_erf | NPU |  | 0.4 | 1.13e-03 |
| gelu_op | NPU |  | 0.4 | 1.18e-03 |
| gelu_tanh_op | NPU |  | 0.4 | 1.11e-03 |
| silu | NPU |  | 0.4 | 1.00e-03 |
| attention_2048 | NPU |  | 1.1 | 2.86e-03 |
| attention_op | NPU |  | 1.1 | 2.84e-03 |
| matmul_large_k | NPU |  | 1.5 | 4.55e-04 |
| matmul_mlp | NPU |  | 0.4 | 4.69e-04 |
| gridsample_triposr | NPU |  | 1.2 | 1.49e-02 |
| gridsample_raw_grid_input | NPU |  | 1.6 | 1.24e+00 |
| gridsample_opset20 | NPU |  | 1.5 | 1.27e-02 |
| gridsample_border | NPU |  | 1.3 | 1.26e-02 |
| gridsample_align | NPU |  | 1.5 | 1.26e-02 |
| gridsample_nearest | NPU |  | 1.7 | 1.29e+00 |
| gridsample_bicubic | split | GridSample | 0.1 |  |
| gridsample_big_plane | NPU |  | 1.7 | 9.07e-02 |
| gridsample_5d | error | [ONNXRuntimeError] : 1 : FAIL : Node '_token_2' OpType:GridSample with domain:com.ms.internal.nhwc was inserted using the NHWC format as requested by QNNExecuti | 0.0 |  |
| einsum_qk | NPU |  | 0.4 | 4.55e-04 |
| einsum_proj | CPU | Einsum | 0.0 |  |
| rope_decomposed | NPU |  | 0.4 | 7.66e-04 |
| rope_op | NPU |  | 0.2 | 1.01e-03 |
| sin_cos | NPU |  | 0.5 | 2.93e-01 |
| scatternd | NPU |  | 0.2 | 4.05e-04 |
| topk_gather | NPU |  | 1.5 | 1.87e-03 |
| nonzero_dynamic | split | NonZero | 0.1 |  |
| dynamic_batch | CPU | MatMul | 0.0 |  |
| conv_transpose | NPU |  | 0.3 | 4.23e-04 |
| pixel_shuffle | NPU |  | 0.4 | 3.77e-04 |
| resize_bilinear | NPU |  | 0.1 | 2.06e-03 |
| group_norm | NPU |  | 0.2 | 8.46e-04 |
| instance_norm | NPU |  | 0.3 | 5.83e-04 |
| cumsum | NPU |  | 0.1 | 1.66e-02 |
