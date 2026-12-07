# تقرير إصلاح توافق ملفات NUP

## النتيجة المثبتة

كان سبب فشل استخراج ملفات NUP في تطبيق Android هو أن `NupExtractor.kt` كان يرفض أي ملف عندما يكون `toc_size` غير قابل للقسمة على 16. هذا الشرط غير صحيح لصيغة NUP الفعلية التي يستخدمها مشروع `peanuts-native`.

صيغة NUP تتطلب أن يكون `blob_offset`، وبدايات الـ extents داخل منطقة البيانات، محاذياً إلى 16 بايت. أما `toc_size` فهو طول منطقة TOC ولا توجد له محاذاة مستقلة. لذلك قد تنتهي منطقة TOC عند عنوان غير محاذٍ، ثم توجد مسافة padding صفرية خارج TOC حتى بداية `blob_offset` المحاذية.

كاتب `peanuts-native` يحسب TOC بهذه الصورة المفاهيمية:

```text
toc_size = toc_header + package_records + directory_records
            + file_records + children + string_pool
blob_offset = align_up(0x80 + toc_size, 16)
```

وبذلك لا يتم تقريب `toc_size` نفسه. أما `tools/nup/nup/pack.py` في المستودع المحلي فكان بالفعل ينتج نفس البنية عملياً، لكنه لم يكن موضحاً بشكل صريح. تم الحفاظ على هذا السلوك، وإضافة helper وتعليق يثبتان أن padding يقع خارج TOC.

## الملفات المعدلة

- `SPEC.md`: استبدال العبارة التي كانت تفرض محاذاة `toc_size`، وتوضيح أن المحاذاة مطلوبة لـ `blob_offset` فقط.
- `tools/nup/nup/read.py`: حذف الفحص غير الفعال `toc_size % 1`، والإبقاء على فحص `blob_offset % 16` مع رسالة خطأ واضحة. هذا يحافظ على قراءة الملفات الجديدة والقديمة ذات TOC غير المحاذى.
- `app/src/main/java/com/nupmanager/NupExtractor.kt`: حذف شرط `tocSize % 16L != 0L` من فحص حدود TOC، وإضافة فحص مستقل وصريح لـ `blobOffset % 16L == 0L`. بقيت فحوص hash والحدود والسجلات والـ extents كما هي.
- `tools/nup/nup/pack.py`: إضافة `_align_up()` وتعليق يوضح أن `toc_size` لا تتم محاذاته وأن padding الصفري بين نهاية TOC وبداية blob خارجي عن TOC.
- `tools/nup/tests/test_nup_compat.py`: إضافة اختبارات ثنائية مستقلة.

لم يتم تغيير أحجام السجلات أو ترتيبها أو codec أو hash أو طريقة ضغط الملفات. ولم يتم حذف أي ميزة.

## الاختبارات المنفذة

تم تشغيل:

```bash
PYTHONPATH=tools/nup python3 -m unittest discover -s tools/nup/tests -v
```

والنتيجة: **4 اختبارات ناجحة**.

الاختبارات تغطي الآتي:

1. إنشاء fixture خام ببنية NUP كاملة تحتوي TOC غير محاذى، ثم فتحه واستخراج محتواه بواسطة `NupReader`.
2. التحقق من أن `blob_offset` محاذٍ إلى 16 وأن المسافة بين نهاية TOC وبداية blob مملوءة بأصفار فعلية وليست جزءاً من TOC.
3. التحقق من SHA-256 للـ TOC.
4. اختبار fixture آخر يمثل ملفاً قديماً باسم مختلف وبـ TOC غير محاذٍ.
5. التحقق من رفض ملف يكون `blob_offset` فيه غير محاذٍ.
6. تشغيل الكاتب الفعلي `pack()` على شجرة ملفات، ثم التحقق من offsets والـ padding وقراءة الملف الناتج واستخراجه.

كما تم تشغيل:

```bash
python3 -m compileall -q tools/nup/nup tools/nup/tests
git diff --check
```

والنتيجة: **ناجحان دون أخطاء صياغة أو whitespace**.

لم توجد ملفات `.nup` فعلية داخل المستودعين أثناء التحليل، لذلك استخدمت الاختبارات fixtures اصطناعية مطابقة للبنية الثنائية، إضافة إلى ملف ينتجه الكاتب المحلي فعلياً. هذه fixtures تختبر حالات TOC غير المحاذى التي كانت سبب المشكلة، وتختبر أيضاً حالة `blob_offset` غير الصالحة.

## بناء تطبيق Android

حاولت تشغيل:

```bash
./gradlew assembleDebug --no-daemon
```

لكن المستودع الحالي لا يحتوي `gradlew` ولا Gradle Wrapper، كما أن أمر `gradle` غير متوفر في البيئة. لذلك تعذر تنفيذ compilation لتطبيق Android في هذه البيئة، وليس بسبب خطأ ظهر في كود Kotlin. لم يتوفر emulator أو جهاز Android لتشغيل `NupExtractor` مباشرة.

التحقق المتاح لكود Android هو مراجعة diff والتأكد من أن التغيير محدود إلى قاعدة المحاذاة المطلوبة، مع بقاء جميع فحوص الحدود، hash، records، codec، وأمان أسماء المسارات كما كانت.

## النسخة الاحتياطية

تم الاحتفاظ بنسخة كاملة من المشروع قبل التعديل في:

```text
/tmp/NUP-backup-before-fix
```

حجمها التقريبي **80 MB**، وتأكد وجود النسخ الأصلية للملفات الأربعة التي تم تعديلها.

## الخلاصة العملية

بعد الإصلاح، يجب أن يقبل تطبيق Android ملفات `peanuts-native` التي تحتوي TOC غير محاذى، مع الاستمرار في رفض ملفات يكون فيها `blob_offset` أو بداية extent غير محاذية. هذا يحقق التوافق مع صيغة `peanuts-native` ويحافظ على التوافق العكسي مع ملفات NUP القديمة الصحيحة.

## تحليل بطء استخراج الملفات الكثيرة

تمت مقارنة طريقة peanuts-native. مسار التثبيت فيه يكتب إلى مسارات `File` محلية مباشرة بواسطة `FileOutputStream`، ولا يستخدم `DocumentFile` لإنشاء كل ملف. أما تطبيق NUP Manager فيكتب إلى مجلد اختاره المستخدم عبر Storage Access Framework، ولذلك يمر كل ملف عبر مزود المستندات في Android.

في الصورة، يوجد عنق زجاجة إضافي داخل التطبيق: كان يتم إطلاق coroutine على واجهة Compose لكل ملف من أصل 103,405 ملفاً. كما كان `findFile()` ينفذ استعلاماً إضافياً قبل إنشاء كل مجلد. تم تحسين ذلك في `NupExtractor.kt` و`MainActivity.kt` عبر:

- تحديث واجهة التقدم كل 128 ملفاً أو كل 250 ms بدلاً من إطلاق مهمة لكل ملف.
- إعادة استخدام buffer بحجم 128 KiB لكل خيط بدلاً من إنشائه لكل ملف.
- إعادة استخدام كائن SHA-256 لكل خيط مع `reset()` بدلاً من إنشاء provider لكل ملف.
- إزالة استعلام `findFile()` لكل مجلد، مع الإبقاء على منع الأسماء المكررة داخل TOC والتحقق من أسماء المسارات.

هذه التحسينات تزيل كلفة كبيرة من مسار الملفات الصغيرة. أما الوصول إلى أقصى سرعة ممكنة مثل peanuts-native، فيتطلب أن يكون مجلد الإخراج مسار `File` محلياً مباشراً؛ مجلدات SAF التي يختارها المستخدم قد تظل أبطأ بسبب مزود التخزين نفسه.

## المصادر المرجعية

[1]: https://github.com/igawa6/peanuts-native "مستودع peanuts-native المستخدم ككاتب NUP مرجعي"
[2]: https://github.com/igawa6/peanuts-native/blob/main/dm/tools/nup_pack.py "كاتب NUP في peanuts-native"
[3]: https://github.com/igawa6/peanuts-native/blob/main/android/app/src/main/java/dev/nxnative/android/Nup.java "قارئ Android المرجعي في peanuts-native"
[4]: https://github.com/a55uka/nup/blob/92089de3/SPEC.md "مواصفة upstream عند commit 92089de3"
