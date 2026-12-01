#!/usr/bin/env python3
"""Linux build helper for this hosted environment; normal Android Studio needs no proxy helper."""
from pathlib import Path
import os,shutil,subprocess,tempfile,urllib.parse,sys
project=Path(__file__).resolve().parents[1]
jdk=os.environ.get('JAVA_HOME')
if not jdk:
    location=Path('/tmp/jdk17/location.txt')
    if location.exists(): jdk=location.read_text().strip()
if not jdk or not (Path(jdk)/'bin/javac').exists(): raise SystemExit('Set JAVA_HOME to an installed JDK 17.')
sdk=os.environ.get('ANDROID_HOME','/tmp/android-sdk')
gradle=os.environ.get('SDR_GRADLE_BIN','/tmp/sdr-toolchain/gradle/gradle-8.11.1/bin/gradle')
if not Path(gradle).exists(): raise SystemExit('Set SDR_GRADLE_BIN to the Gradle 8.11.1 executable.')
if not (project/'signing/debug.keystore').exists(): raise SystemExit('Configure the matching development signing key privately before building updates.')
env=os.environ.copy();env.update(JAVA_HOME=jdk,ANDROID_HOME=sdk,ANDROID_SDK_ROOT=sdk)
env['PATH']=str(Path(jdk)/'bin')+os.pathsep+env['PATH']
opts=[]
with tempfile.TemporaryDirectory(prefix='sdr-build-env-') as directory:
    cert=env.get('CODEX_PROXY_CERT')
    if cert:
        directory=Path(directory);trust=directory/'cacerts';pem=directory/'proxy.pem'
        shutil.copy(Path(jdk)/'lib/security/cacerts',trust)
        pem.write_text(cert) if '-----BEGIN CERTIFICATE-----' in cert else shutil.copy(cert,pem)
        subprocess.run([str(Path(jdk)/'bin/keytool'),'-importcert','-noprompt','-alias','sdr-host-proxy','-file',str(pem),'-keystore',str(trust),'-storepass','changeit'],check=True,capture_output=True)
        opts.append('-Djavax.net.ssl.trustStore='+str(trust))
    proxy=urllib.parse.urlparse(env.get('HTTPS_PROXY',''))
    if proxy.hostname:
        for scheme in ['http','https']:
            opts += [f'-D{scheme}.proxyHost={proxy.hostname}',f'-D{scheme}.proxyPort={proxy.port or 80}']
        opts.append('-Dhttp.nonProxyHosts=localhost|127.*|[::1]')
    env['JAVA_TOOL_OPTIONS']=env['GRADLE_OPTS']=' '.join(opts)
    (project/'local.properties').write_text('sdk.dir='+sdk+'\n')
    args=sys.argv[1:] or [':core:test',':app:assembleFullDebug',':app:assemblePlayDebug',':app:lintFullDebug',':app:lintPlayDebug']
    raise SystemExit(subprocess.run([gradle,'-p',str(project),'--no-daemon','--max-workers=1',*args],env=env).returncode)
