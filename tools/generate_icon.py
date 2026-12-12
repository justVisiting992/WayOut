from PIL import Image, ImageDraw
import os, base64, io
import sys
src=sys.argv[1] if len(sys.argv)>1 else os.path.expanduser('~/workspace/user/media_library/image/1797075624066.jpg')
proj=os.path.expanduser('~/workspace/wayout-app/project')
im=Image.open(src).convert('RGB')
w,h=im.size; s=min(w,h); im=im.crop(((w-s)//2,(h-s)//2,(w+s)//2,(h+s)//2))
# master 1024, rounded mask removing white corners, radius sampled from artwork rim
master=im.resize((1024,1024), Image.LANCZOS).convert('RGBA')
mask=Image.new('L',(1024,1024),0); d=ImageDraw.Draw(mask)
d.rounded_rectangle([2,2,1021,1021], radius=184, fill=255)
master.putalpha(mask)
os.makedirs(f'{proj}/app/icon',exist_ok=True)
master.save(f'{proj}/app/icon/ic_launcher_master.png',optimize=True)
buf=io.BytesIO(); master.save(buf,'PNG',optimize=True)
b64=base64.encodebytes(buf.getvalue()).decode()
open(f'{proj}/app/icon/ic_launcher_master.png.b64','w').write(b64)
print('master png bytes',len(buf.getvalue()),'b64 chars',len(b64))

def ring(img):
    n=img.size[0]; scale=4; big=img.resize((n*scale,n*scale),Image.LANCZOS)
    # diagonal gradient teal bottom-left to orange top-right
    grad=Image.new('RGBA',(n*scale,n*scale))
    px=grad.load(); c1=(18,194,200,255); c2=(255,138,61,255)
    for y in range(n*scale):
        for x in range(n*scale):
            t=(x+(n*scale-1-y))/(2*(n*scale-1))
            px[x,y]=tuple(int(c1[i]+(c2[i]-c1[i])*t) for i in range(4))
    ringmask=Image.new('L',(n*scale,n*scale),0); rd=ImageDraw.Draw(ringmask)
    inset=max(2,int(n*scale*0.012)); width=max(2,int(n*scale*0.018)); radius=int(n*scale*0.175)
    rd.rounded_rectangle([inset,inset,n*scale-1-inset,n*scale-1-inset],radius=radius,outline=255,width=width)
    big.alpha_composite(Image.composite(grad,Image.new('RGBA',grad.size,(0,0,0,0)),ringmask))
    return big.resize((n,n),Image.LANCZOS)

dens={'mdpi':48,'hdpi':72,'xhdpi':96,'xxhdpi':144,'xxxhdpi':192}
for name,size in dens.items():
    d=f'{proj}/app/src/main/res/mipmap-{name}'; os.makedirs(d,exist_ok=True)
    ring(master.resize((size,size),Image.LANCZOS)).save(f'{d}/ic_launcher.png',optimize=True)
    ring(master.resize((size,size),Image.LANCZOS)).save(f'{d}/ic_launcher_round.png',optimize=True)
    fg=int(size*2.25)
    master.resize((fg,fg),Image.LANCZOS).save(f'{d}/ic_launcher_foreground.png',optimize=True)
    print(name,size,fg)
os.makedirs(os.path.expanduser('~/workspace/wayout-icons'),exist_ok=True)
ring(master.resize((512,512),Image.LANCZOS)).save(os.path.expanduser('~/workspace/wayout-icons/store-icon-512.png'),optimize=True)
ring(master.resize((512,512),Image.LANCZOS)).save(f'{proj}/app/icon/preview-512.png',optimize=True)
