#!/usr/bin/env python3
"""Inventory actual resolved debug runtime artifacts and retain their notices.
First run Gradle :app:publicationInventory with runtime-inventory.init.gradle.
Uses cached POMs/artifacts only; no network and no inferred license on missing POM.
"""
from pathlib import Path
import hashlib
import io
import json
import os
import shutil
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[2]
NS = {'m':'http://maven.apache.org/POM/4.0.0'}

def sha(data):
    return hashlib.sha256(data).hexdigest()

def notices(data, suffix, label):
    result = []
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        for name in sorted(z.namelist()):
            base = Path(name).name.lower()
            if any(k in base for k in ('license','notice','copying')) and not name.endswith('/'):
                blob = z.read(name)
                try:
                    text = blob.decode('utf-8')
                except UnicodeDecodeError:
                    continue
                result.append((label+'!'+name, text))
            elif suffix == '.aar' and name == 'classes.jar':
                result.extend(notices(z.read(name), '.jar', label+'!classes.jar'))
    return result

def main():
    cache = Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
    evidence = []
    rows = []
    for item in json.loads((ROOT/'build/publication-artifacts.json').read_text()):
        if item['group'] == 'Zare':
            continue
        coord = ':'.join(item[k] for k in ('group','name','version'))
        poms = sorted((cache/item['group']/item['name']/item['version']).glob('*/*.pom'))
        if not poms:
            raise SystemExit('Missing exact POM: '+coord)
        pom = poms[0].read_bytes()
        tree = ET.fromstring(pom)
        license_rows = [{k:e.findtext('m:'+k,namespaces=NS) for k in ('name','url')} for e in tree.findall('m:licenses/m:license',NS)]
        # This small Guava interface artifact omits POM license metadata; retain its
        # own META-INF license instead of asserting that omission means public domain.
        path = Path(item['file'])
        embedded = notices(path.read_bytes(),path.suffix,coord)
        if coord == 'com.google.guava:listenablefuture:1.0':
            embedded.append(('licenses/Guava-ListenableFuture-1.0-header.txt',(ROOT/'licenses/Guava-ListenableFuture-1.0-header.txt').read_text()))
        if not license_rows and not embedded:
            raise SystemExit('Unresolved artifact license: '+coord)
        evidence.append('ARTIFACT: '+coord+'\nPOM:\n'+pom.decode('utf-8')+'\n\n'+'\n\n'.join('SOURCE: '+n+'\n'+t for n,t in embedded))
        rows.append({'coordinate':coord,'artifact':path.name,'sha256':sha(path.read_bytes()),'pomSha256':sha(pom),'licenses':license_rows,'embeddedNotices':[n for n,_ in embedded],'source':tree.findtext('m:scm/m:url',namespaces=NS) or tree.findtext('m:url',namespaces=NS)})
    (ROOT/'licenses/MAVEN-EVIDENCE.txt').write_text('\n\n'.join(evidence)+'\n')
    (ROOT/'licenses/RUNTIME_DEPENDENCIES.json').write_text(json.dumps(rows,indent=2)+'\n')
    for source in (ROOT/'licenses').rglob('*'):
        if source.is_file():
            dest = ROOT/'app/src/main/assets/licenses'/source.relative_to(ROOT/'licenses')
            dest.parent.mkdir(parents=True,exist_ok=True)
            shutil.copyfile(source,dest)
    print('PASS:',len(rows),'resolved external artifacts with POM or embedded license evidence')

if __name__ == '__main__':
    main()
