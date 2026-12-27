"""Build or test with Android SDK command-line tools, without a Gradle or Maven client."""
from pathlib import Path
import hashlib, os, shutil, subprocess, sys, urllib.request, zipfile

ROOT = Path(__file__).resolve().parent
os.chdir(ROOT)
SRC = ROOT / 'app/src/main'
OUT = ROOT / 'build/sdk'
CACHE = Path(os.environ.get('YJ_CACHE', str(OUT / 'cache'))).absolute()
CACHE.mkdir(parents=True,exist_ok=True)
OUT.mkdir(parents=True,exist_ok=True)
JDK = Path(os.environ.get('JAVA_HOME', ''))/'bin'
def exe(path):
    return str(path)+('.exe' if os.name=='nt' else '')
def j(name):
    return exe(JDK/name) if os.environ.get('JAVA_HOME') else name
def run(*args):
    subprocess.run([str(x) for x in args],check=True)
def dep(relative,digest):
    dst = CACHE / relative.split('/')[-1]
    if not dst.exists():
        print('Fetching',dst.name,flush=True)
        tmp=dst.with_suffix('.part')
        with urllib.request.urlopen('https://repo.maven.apache.org/maven2/'+relative,timeout=150) as r, tmp.open('wb') as out:
            shutil.copyfileobj(r,out)
        tmp.replace(dst)
    check=hashlib.sha256()
    with dst.open('rb') as f:
        for part in iter(lambda:f.read(1024*1024),b''):check.update(part)
    if check.hexdigest()!=digest:sys.exit('Unexpected SHA-256: '+str(dst))
    return dst
def reset(d):
    if d.exists():shutil.rmtree(d)
    d.mkdir(parents=True)
http=dep('com/squareup/okhttp3/okhttp/3.14.9/okhttp-3.14.9.jar','2570fab55515cbf881d7a4ceef49fc515490bc027057e666776a2832465aeca0')
okio=dep('com/squareup/okio/okio/1.17.5/okio-1.17.5.jar','19a7ff48d86d3cf4497f7f250fbf295f430c13a528dd5b7b203f821802b886ad')
def classpath(*args):return os.pathsep.join(str(x) for x in args)
if '--tests' in sys.argv:
    jsonlib=dep('org/json/json/20240303/json-20240303.jar','3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed')
    cv=dep('org/openpnp/opencv/4.9.0-0/opencv-4.9.0-0.jar','17823d249cb8ba18bc3cdb878db84936694d1cfaeac0f95517e320c8a8c458d9')
    t=OUT/'tests';reset(t)
    sources=[SRC/'java/com/yingjian/ar'/f for f in ('Vision.java','ArMath.java','Dav.java','Transfer.java','Baidu.java','BaiduAuth.java')]
    run(j('javac'),'--release','8','-Xlint:-options','-encoding','UTF-8','-d',t,'-cp',classpath(http,okio,cv,jsonlib),*sources,*sorted((ROOT/'tests').glob('*.java')))
    for test in ['ArMathTest','VisionTest','AssetTest','DavTest','BaiduAuthTest','BaiduTest','TransferTest']:
        run(j('java'),'-ea','-cp',classpath(t,http,okio,cv,jsonlib),'com.yingjian.ar.'+test,*([SRC/'assets'] if test in ('AssetTest','TransferTest') else []))
    sys.exit(0)
sdk=os.getenv('ANDROID_HOME') or os.getenv('ANDROID_SDK_ROOT')
if not sdk:sys.exit('Set ANDROID_HOME to your Android SDK directory.')
sdk=Path(sdk).absolute(); tools=sdk/'build-tools/35.0.0';platform=sdk/'platforms/android-35/android.jar'
aapt=exe(tools/'aapt2')
if not platform.exists() or not Path(aapt).exists():sys.exit('Install Android SDK Platform 35 and Build-Tools 35.0.0')
aar=dep('org/opencv/opencv/4.13.0/opencv-4.13.0.aar','a8c9b0929d8d6367bb476320a1f36587db2b57ea18d8f7521ce509514903ca04')
cv=OUT/'opencv';gen=OUT/'gen';classes=OUT/'classes';dex=OUT/'dex'
for d in (cv,gen,classes,dex):reset(d)
with zipfile.ZipFile(aar) as z:
    for f in z.namelist():
        if f.startswith('res/') or f=='classes.jar':z.extract(f,cv)
manifest=(SRC/'AndroidManifest.xml').read_text(encoding='utf8').replace('<manifest ','<manifest package="com.yingjian.ar" android:versionCode="3" android:versionName="0.2.1" ').replace('<application ','<application android:extractNativeLibs="true" ')
(OUT/'AndroidManifest.xml').write_text(manifest,encoding='utf8')
for path,arch in [(cv/'res','cv.zip'),(SRC/'res','res.zip')]:
    run(aapt,'compile','--dir',path,'-o',OUT/arch)
base=OUT/'base.apk'
run(aapt,'link','-I',platform,'-o',base,'--min-sdk-version',28,'--target-sdk-version',35,'--manifest',OUT/'AndroidManifest.xml','-A',SRC/'assets','-0','mp4','--java',gen,'--extra-packages','org.opencv',OUT/'res.zip',OUT/'cv.zip')
deps=[cv/'classes.jar',http,okio]
run(j('javac'),'-encoding','UTF-8','-source','8','-target','8','-Xlint:-options','-bootclasspath',classpath(platform,tools/'core-lambda-stubs.jar'),'-cp',classpath(*deps),'-d',classes,*sorted((SRC/'java').rglob('*.java')),*sorted(gen.rglob('*.java')))
run(j('jar'),'cf',OUT/'app.jar','-C',classes,'.')
run(j('java'),'-Xmx1800m','-cp',tools/'lib/d8.jar','com.android.tools.r8.D8','--release','--min-api',28,'--lib',platform,'--thread-count',3,'--output',dex,OUT/'app.jar',*deps)
key=Path(os.environ.get('YJ_DEBUG_KEY',str(OUT/'preview.jks')))
if not key.exists():
    run(j('keytool'),'-genkeypair','-keystore',key,'-alias','test','-storepass','android','-keypass','android','-keyalg','RSA','-keysize',3072,'-validity',7500,'-dname','CN=YingJian Local Preview')
abis=['x86'] if '--x86' in sys.argv else ['x86_64'] if '--x64' in sys.argv else ['arm64-v8a','armeabi-v7a']
with zipfile.ZipFile(aar) as source, zipfile.ZipFile(base,'a',zipfile.ZIP_DEFLATED,compresslevel=4) as package:
    for f in dex.glob('*.dex'):package.write(f,f.name)
    for f in source.namelist():
        if f.endswith('.so') and any(f.startswith('jni/'+abi+'/') for abi in abis):package.writestr('lib/'+f[4:],source.read(f))
run(exe(tools/'zipalign'),'-P',16,'-f',4,base,OUT/'aligned.apk')
apk=OUT/('YingJian-0.2-'+('arm' if len(abis)>1 else abis[0])+'.apk')
signer=tools/'lib/apksigner.jar'
run(j('java'),'-jar',signer,'sign','--ks',key,'--ks-pass','pass:android','--out',apk,OUT/'aligned.apk')
run(j('java'),'-jar',signer,'verify','--verbose',apk)
run(exe(tools/'zipalign'),'-c','-P',16,4,apk)
print(apk)
