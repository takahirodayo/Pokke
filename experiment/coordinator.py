import subprocess,json,time,sys,pathlib
def run(role,payload):
    start=time.time()
    p=subprocess.Popen([sys.executable,"fake_runtime.py",role],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True,cwd=pathlib.Path(__file__).parent)
    return p,start,payload
procs=[run("design",{"request":"design task"}),run("review",{"request":"review task","design_ref":"design output only"})]
results=[]
for p,start,payload in procs:
    out,err=p.communicate(json.dumps(payload))
    results.append({"returncode":p.returncode,"stdout":out.strip(),"stderr":err.strip(),"elapsed":round(time.time()-start,3)})
print(json.dumps(results,ensure_ascii=False,indent=2))
pathlib.Path(__file__).with_name("result.json").write_text(json.dumps(results,ensure_ascii=False,indent=2))
