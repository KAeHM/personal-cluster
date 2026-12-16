"""Bootstrap Contabo ECR after the CloudFormation stack, using AWS SSO."""
import base64
import json
from pathlib import Path
import subprocess

import sys

root = Path(__file__).resolve().parents[1]/'platform'/'jenkins'
def run(*args,data=None,missing=False):
    p = subprocess.run(args,input=data,capture_output=True)
    if p.returncode:
        if missing and b'NotFound' in p.stderr:
            return None
        raise RuntimeError(f'{args[0]} {args[1]} failed with code {p.returncode}')
    return p.stdout

def aws(*args):
    return json.loads(run('aws',*args,'--region','eu-central-1','--output','json') or b'{}')

def seal(role):
    name = 'ecr-orblivio-'+role
    user = 'contabo-orblivio-ecr-'+role
    path = root/'orblivio-registry'/(name+'.json')
    keys = aws('iam','list-access-keys','--user-name',user)['AccessKeyMetadata']
    if path.exists() and keys:
        print('Already sealed',name)
        return
    if keys or path.exists():
        raise RuntimeError('Reconcile existing IAM key and sealed document for '+role)
    key = aws('iam','create-access-key','--user-name',user)['AccessKey']
    try:
        doc = {'kind':'Secret','apiVersion':'v1','metadata':{'name':name,'namespace':'ci-system'},
               'type':'Opaque','stringData':{'AWS_ACCESS_KEY_ID':key['AccessKeyId'],'AWS_SECRET_ACCESS_KEY':key['SecretAccessKey']}}
        sealed = json.loads(run('kubeseal','--controller-namespace','kube-system','--controller-name','sealed-secrets-controller',
                                '--format','json',data=json.dumps(doc).encode()))
        if sealed['kind'] != 'SealedSecret' or sorted(sealed['spec']['encryptedData']) != sorted(doc['stringData']):
            raise ValueError('Unexpected sealed response')
        with path.open('x') as out:
            json.dump(sealed,out,indent=2)
            out.write('\n')
    except Exception:
        aws('iam','delete-access-key','--user-name',user,'--access-key-id',key['AccessKeyId'])
        raise
    print('Sealed',name)

def placeholder(namespace,name):
    args = ('kubectl','-n',namespace)
    current=run(*args,'get','secret',name,'-o','json',missing=True)
    if current is not None:
        saved=json.loads(current)
        if saved.get('type')!='kubernetes.io/dockerconfigjson' or saved['metadata'].get('labels',{}).get('ci.kaehm.dev/ecr')!='orblivio':
            raise ValueError('Unexpected existing secret '+name)
        return
    doc = {'kind':'Secret','apiVersion':'v1','metadata':{'name':name,'namespace':namespace,
            'labels':{'ci.kaehm.dev/ecr':'orblivio'}},'type':'kubernetes.io/dockerconfigjson',
            'data':{'.dockerconfigjson':base64.b64encode(b'{"auths":{}}').decode()}}
    run(*args,'create','-f','-',data=json.dumps(doc).encode())
    print('Prepared',namespace,name)

if __name__=='__main__':
    if run('kubectl','config','current-context').strip()!=b'personal-contabo' or aws('sts','get-caller-identity')['Account']!='756917284699':
        sys.exit('Wrong cluster or AWS account')
    for role in ('read','publish'):
        seal(role)
    for ns in ('comunidades-qa','comunidades-prod'):
        placeholder(ns,'orblivio-ecr')
    placeholder('ci-build','orblivio-publisher')
