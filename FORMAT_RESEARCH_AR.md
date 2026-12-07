# نتائج بحث صيغ Layout وMSBT

## BFLYT
- توثيق 3DSkit يثبت أن الملف يحتوي رأساً ثم أقساماً، وأن شجرة الـ panes تُبنى من أقسام pane متبوعة بـ pas1 وpae1.
- بنية pane المشتركة تتضمن flags وorigin وalpha وscale والاسم 32 بايت ثم translation/rotation/scale/width/height.
- قسم txt1 يحتوي طول النص، material/font index، وحقول محاذاة النص: horizontal وvertical ضمن byte alignment، ثم line alignment، وإحداثيات وحجم الخط ومؤشرات النص.
- ثوابت TEXT ALIGNMENT: 0 Undefined، 1 Left، 2 Center، 3 Right.
- أسماء الأنواع والأقسام التي سيعرضها التطبيق لا تُفترض إلا عند وجود magic قابل للتحقق.

المصدر:
- https://github.com/Tyulis/3DSkit/blob/master/doc/BFLYT.md

## BFLAN
- محلل peanuts-native المرجعي يتحقق من magic FLAN، endian marker FEFF، وعدد الأقسام، ثم يبحث عن pai1.
- pai1 يضم frame count وflags وقائمة textures وentries. كل entry يرتبط باسم pane، وكل tag يضم targets/curves.
- في المستكشف الحالي ستُعرض أسماء entries وtags فقط بعد نجاح حدود offsets، دون تعديل الملف.

المصدر البرمجي:
- /tmp/peanuts-native/android/app/src/main/java/dev/peanuts/mods/Bflan.java

## MSBT
- الملف يبدأ بـ MsgStdBn، ويضم أقسام LBL1 وTXT2 وATR1 وTSY1 بحسب الملف.
- LBL1 يربط labels بمؤشرات الرسائل، وTXT2 يضم UTF-16 strings مع control tags، وATR1 سمات game-specific.
- محلل peanuts-native المرجعي يقرأ endian/version، يتحقق من حدود الأقسام، labels وTXT2، ويفك النصوص مع إبقاء control tags خاماً.
- التطبيق سيعرض النصوص فقط عندما ينجح parser وحدود الأقسام؛ وإلا سيعرض detection/metadata دون ادعاء تحليل النص.

المصادر:
- https://nintendo-formats.com/libs/lms/msbt.html
- /tmp/peanuts-native/android/app/src/main/java/dev/peanuts/mods/Msbt.java

## قرار التنفيذ
- القراءة من NUP مباشرة عبر نسخة cache مؤقتة، دون استخراج الملفات إلى SAF.
- التصدير ينسخ الملفات المحددة فقط إلى ZIP مع مسارات أصلية نسبية ويضيف تقريراً Markdown.
- لا تعديل على NUP أو ملفات اللعبة.
