import sys,json,time
role=sys.argv[1]
data=json.load(sys.stdin)
time.sleep(0.2)
print(json.dumps({"role":role,"input":data,"output":f"{role} response","status":"ok"},ensure_ascii=False))
