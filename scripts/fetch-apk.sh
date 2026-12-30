#!/bin/bash
# fetch-apk.sh <full sha> <name.apk> <empty or new folder>: waits for the CI of that commit, downloads
# the debug APK, and checks that it is signed with the usual key (else it does not install over the last one).
set -u
D=$3; mkdir -p "$D"; R=repos/anderewrey/sillon/actions
until r=$(gh api "$R/runs?head_sha=$1&event=push" --jq '.workflow_runs[0]|select(.status=="completed").id') && [ -n "$r" ]; do sleep 20; done
gh api $R/runs/$r --jq '"run \(.id) \(.conclusion)"'
if [ "$(gh api $R/runs/$r --jq .conclusion)" != success ]; then j=$(gh api $R/runs/$r/jobs --jq '.jobs[0].id'); gh api $R/jobs/$j/logs | cut -c30- | grep -E "^e: |rror:|went wrong" -A3 | head -30; exit; fi
id=$(gh api $R/runs/$r/artifacts --jq '.artifacts[]|select(.name=="sillon-debug-apk").id'); gh api $R/artifacts/$id/zip > $D/a.zip; unzip -oq $D/a.zip -d $D; mv $D/app-debug.apk $D/$2
python3 -I - $D/$2 <<'PY'
import sys,struct,hashlib
d=open(sys.argv[1],'rb').read(); e=d.rfind(b'PK\x05\x06'); cd=struct.unpack('<I',d[e+16:e+20])[0]
size=struct.unpack('<Q',d[cd-24:cd-16])[0]; b=d[cd-size:cd-24]; i=0
while i<len(b):
    n,k=struct.unpack('<QI',b[i:i+12]); v=b[i+12:i+8+n]
    if k==0x7109871a:
        j=v.find(b'\x30\x82'); l=struct.unpack('>H',v[j+2:j+4])[0]; c=hashlib.sha256(v[j:j+4+l]).hexdigest()[:16]
        print('key',c,'SAME as installed' if c=='9e026e8461e03438' else 'DIFFERENT')
    i+=8+n
PY
ls -l $D/$2
