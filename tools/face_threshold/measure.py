import numpy as np, cv2, io, sys, json
import pyarrow.parquet as pq
from ai_edge_litert.interpreter import Interpreter
T=np.array([[38.2946,51.6963],[73.5318,51.5014],[41.5493,92.3655],[70.7299,92.2041]],np.float32)  # eyeL, eyeR, mouthL, mouthR (image side)
det=cv2.FaceDetectorYN.create('yunet.onnx','',(250,250),0.6,0.3,50)
it=Interpreter('MobileFaceNet.tflite'); it.allocate_tensors()
ii=it.get_input_details()[0]['index']; oi=it.get_output_details()[0]['index']
def umeyama(src,dst):
    # similarity transform src->dst (least squares), same math as the Kotlin FaceAligner
    ms,md=src.mean(0),dst.mean(0); s0,d0=src-ms,dst-md
    a=(s0*d0).sum(); b=(s0[:,0]*d0[:,1]-s0[:,1]*d0[:,0]).sum(); n=(s0**2).sum()
    c,s=a/n,b/n
    M=np.array([[c,-s,0],[s,c,0]],np.float32); M[:,2]=md-M[:,:2]@ms
    return M
def faces(img):
    h,w=img.shape[:2]; det.setInputSize((w,h)); _,f=det.detect(img)
    if f is None: return None
    cx,cy=w/2,h/2
    f=min(f,key=lambda r:(r[0]+r[2]/2-cx)**2+(r[1]+r[3]/2-cy)**2)
    lm=f[4:14].reshape(5,2)
    eyes=sorted(lm[:2].tolist()); mouth=sorted(lm[3:5].tolist())
    return f[:4], np.array(eyes+mouth,np.float32)
def emb(crop, bgr2rgb=True):
    x=crop[:,:,::-1] if bgr2rgb else crop
    x=(x.astype(np.float32)-127.5)/128.0
    it.set_tensor(ii,x[None]); it.invoke(); e=it.get_tensor(oi)[0]
    return e/np.linalg.norm(e)
def crops(img):
    r=faces(img)
    if r is None: return None
    box,pts=r
    al=cv2.warpAffine(img,umeyama(pts,T),(112,112),borderValue=0)
    al2=cv2.warpAffine(img,umeyama(pts[:2],T[:2]),(112,112),borderValue=0)
    x,y,w,h=box; x0,y0=int(max(0,x)),int(max(0,y)); bx=cv2.resize(img[y0:int(y+h),x0:int(x+w)],(112,112))
    return {'align4':al,'align_eyes':al2,'box':bx}
t=pq.read_table('pairs_test.parquet').to_pylist()
res={k:{'same':[],'diff':[]} for k in ['align4','align4_bgr','align_eyes','box']}
miss=0
for r in t:
    a=cv2.imdecode(np.frombuffer(r['img_0']['bytes'],np.uint8),1); b=cv2.imdecode(np.frombuffer(r['img_1']['bytes'],np.uint8),1)
    ca,cb=crops(a),crops(b)
    if ca is None or cb is None: miss+=1; continue
    key='same' if r['pair']==1 else 'diff'
    for k in ['align4','align_eyes','box']:
        res[k][key].append(float(emb(ca[k])@emb(cb[k])))
    res['align4_bgr'][key].append(float(emb(ca['align4'],False)@emb(cb['align4'],False)))
print('pairs',len(t),'no-face',miss)
for k,v in res.items():
    s,d=np.array(v['same']),np.array(v['diff'])
    ths=np.linspace(-0.2,1,1201); acc=[((s>=th).sum()+(d<th).sum())/(len(s)+len(d)) for th in ths]
    best=ths[int(np.argmax(acc))]
    def far(th): return (d>=th).mean()
    def frr(th): return (s<th).mean()
    t01=np.quantile(d,0.999); t1=np.quantile(d,0.99)
    print(f"{k}: n_same={len(s)} n_diff={len(d)} same mean={s.mean():.3f} p5={np.quantile(s,.05):.3f} p50={np.median(s):.3f} | diff mean={d.mean():.3f} p95={np.quantile(d,.95):.3f} p99={t1:.3f} p99.9={t01:.3f} max={d.max():.3f} | best-acc th={best:.3f} acc={max(acc):.4f} | at FAR1% th={t1:.3f} TAR={1-frr(t1):.3f} | at FAR0.1% th={t01:.3f} TAR={1-frr(t01):.3f}")
json.dump(res,open('similarities.json','w'))
