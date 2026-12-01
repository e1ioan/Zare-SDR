from pathlib import Path
import urllib.request,xml.etree.ElementTree as E,hashlib,zipfile,tarfile,stat,os,shutil,concurrent.futures
sdk=Path('/tmp/android-sdk');sdk.mkdir(exist_ok=True)
cache=Path('/tmp/zare-downloads');cache.mkdir(exist_ok=True)
xml=urllib.request.urlopen('https://dl.google.com/android/repository/repository2-1.xml').read()
root=E.fromstring(xml)
packages={x.attrib['path']:x for x in root.iter() if x.tag.endswith('remotePackage')}
required=['platforms;android-36','build-tools;36.0.0','ndk;28.2.13676358','cmake;3.22.1','platform-tools']
if 'cmake;3.22.1' not in packages:
 more=E.fromstring(urllib.request.urlopen('https://dl.google.com/android/repository/repository2-3.xml').read());packages.update({x.attrib['path']:x for x in more.iter() if x.tag.endswith('remotePackage')})
 def_licenses=[]
else:def_licenses=[]
licenses={x.attrib['id']:x.text.strip() for r in [root,locals().get('more',root)] for x in r.iter() if x.tag.endswith('license') and x.text}
(sdk/'licenses').mkdir(exist_ok=True)
for name,body in licenses.items():(sdk/'licenses'/name).write_text(hashlib.sha1(body.encode()).hexdigest()+'\n')
def download(url,dest,expected=None):
 temp=dest.with_suffix('.partial')
 with urllib.request.urlopen(url,timeout=90) as r,temp.open('wb') as out:shutil.copyfileobj(r,out,1024*1024)
 if expected:assert hashlib.sha1(temp.read_bytes()).hexdigest()==expected
 temp.rename(dest);print('Downloaded',dest.name,round(dest.stat().st_size/1e6),'MB',flush=True)
 return dest
def extract_zip(src,target,strip):
 target.mkdir(parents=True,exist_ok=True)
 with zipfile.ZipFile(src) as z:
  for item in z.infolist():
   parts=Path(item.filename).parts[strip:]
   if not parts:continue
   assert not any(x in {'..','/'} for x in parts)
   p=target.joinpath(*parts);mode=item.external_attr>>16
   if item.is_dir():p.mkdir(parents=True,exist_ok=True);continue
   p.parent.mkdir(parents=True,exist_ok=True)
   if stat.S_ISLNK(mode):
    link=z.read(item).decode();assert not Path(link).is_absolute();p.symlink_to(link)
   else:
    with z.open(item) as i,p.open('wb') as o:shutil.copyfileobj(i,o,1024*1024)
    if mode:os.chmod(p,mode&0o777)
 print('Installed',target,flush=True)
def sdk_task(key):
 pkg=packages[key];choices=[]
 for a in pkg.findall('.//archive'):
  host=a.findtext('host-os')
  if host not in (None,'linux'):continue
  complete=a.find('complete')
  if complete is not None:choices.append(complete)
 assert len(choices)==1,(key,len(choices))
 c=choices[0];url=c.findtext('url');dest=download('https://dl.google.com/android/repository/'+url,cache/Path(url).name,c.findtext('checksum'))
 with zipfile.ZipFile(dest) as z: names=[n for n in z.namelist() if n.endswith('source.properties')]
 # CMake archives are already rooted at bin/share; other packages have one archive root.
 strip=0 if key.startswith('cmake') else 1
 extract_zip(dest,sdk.joinpath(*key.split(';')),strip)
def jdk_task():
 p=download('https://cdn.azul.com/zulu/bin/zulu17.70.113-ca-jdk17.0.21.0.3-linux_x64.tar.gz',cache/'jdk17.tgz')
 dest=Path('/tmp/zulu-jdk');dest.mkdir(exist_ok=True)
 with tarfile.open(p) as t:t.extractall(dest,filter='data')
 java=next(dest.glob('*/bin/javac')).parents[1];Path('/tmp/jdk17').mkdir(exist_ok=True);Path('/tmp/jdk17/location.txt').write_text(str(java));print('Installed JDK',java,flush=True)
def gradle_task():
 p=download('https://services.gradle.org/distributions/gradle-8.11.1-bin.zip',cache/'gradle.zip')
 assert hashlib.sha256(p.read_bytes()).hexdigest()=='f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6'
 extract_zip(p,Path('/tmp/sdr-toolchain/gradle/gradle-8.11.1'),1)
with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
 futures=[pool.submit(sdk_task,k) for k in required]+[pool.submit(jdk_task),pool.submit(gradle_task)]
 for f in concurrent.futures.as_completed(futures):f.result()
print('Toolchain ready',flush=True)
