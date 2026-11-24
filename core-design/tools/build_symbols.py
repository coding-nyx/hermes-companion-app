#!/usr/bin/env python3
"""Package Google's unmodified quadratic SVG outlines into a small TrueType icon font.
No runtime download or third-party build dependency. Sources + upstream Git blob SHAs
are retained alongside this script; Apache-2.0 notice ships in assets/licenses.
"""
import json, math, re, struct, pathlib, xml.etree.ElementTree as ET
root=pathlib.Path(__file__).resolve().parent.parent
sources=json.loads((root/'tools/material-symbols-source.json').read_text())
def pack(fmt,*v): return struct.pack('>'+fmt,*v)
def padded(b): return b+b'\0'*((-len(b))%4)
def checksum(b): return sum(struct.unpack('>'+str(len(padded(b))//4)+'I',padded(b))) & 0xffffffff

def contours(svg):
    result=[]; cur=[]; pos=0j; start=0j; control=None
    for element in ET.fromstring(svg):
        if element.tag.split('}')[-1]!='path': continue
        tokens=re.findall(r'[A-Za-z]|[-+]?(?:\d*\.\d+|\d+)(?:[eE][-+]?\d+)?',element.attrib['d'])
        i=0; cmd=None
        def point(z,on=True): cur.append((round(z.real),round(-z.imag),on))
        while i<len(tokens):
            if tokens[i].isalpha(): cmd=tokens[i]; i+=1
            if cmd.upper()=='Z':
                if cur and cur[-1][:2]==cur[0][:2]:cur.pop()
                if len(cur)>1:result.append(cur)
                cur=[];pos=start;control=None;cmd=None;continue
            n={'M':2,'L':2,'H':1,'V':1,'Q':4,'T':2}[cmd.upper()]
            v=list(map(float,tokens[i:i+n]));i+=n
            rel=cmd.islower(); origin=pos if rel else 0j
            old=pos
            if cmd.upper() in ('M','L','T'):
                pos=origin+complex(*v)
                if cmd.upper()=='M':
                    if cur:result.append(cur);cur=[]
                    start=pos;point(pos);cmd='l' if rel else 'L';control=None
                elif cmd.upper()=='T':
                    c=2*old-control if control is not None else old
                    point(c,False);point(pos);control=c
                else:point(pos);control=None
            elif cmd.upper()=='H':pos=complex(v[0]+(old.real if rel else 0),old.imag);point(pos);control=None
            elif cmd.upper()=='V':pos=complex(old.real,v[0]+(old.imag if rel else 0));point(pos);control=None
            elif cmd.upper()=='Q':
                control=origin+complex(*v[:2]);pos=origin+complex(*v[2:]);point(control,False);point(pos)
        if cur:result.append(cur)
    return result

def glyph(cs):
    pts=[p for c in cs for p in c]
    if not pts:return pack('hhhhh',0,0,0,0,0)
    xs=[p[0] for p in pts];ys=[p[1] for p in pts]
    out=pack('hhhhh',len(cs),min(xs),min(ys),max(xs),max(ys));total=0
    for c in cs:total+=len(c);out+=pack('H',total-1)
    out+=pack('H',0)+bytes(1 if p[2] else 0 for p in pts)
    for dim in (0,1):
        prev=0
        for p in pts:out+=pack('h',p[dim]-prev);prev=p[dim]
    return padded(out)

cs=[[]]+[contours(s['svg']) for s in sources]
glyphs=[glyph(c) for c in cs];loca=[0]
for g in glyphs:loca.append(loca[-1]+len(g))
n=len(glyphs)
tables={}
tables['glyf']=b''.join(glyphs);tables['loca']=b''.join(pack('I',x) for x in loca)
tables['head']=pack('IIIIHHQQhhhhHHhhh',0x10000,0x10000,0,0x5f0f3cf5,3,960,0,0,0,0,960,960,0,8,2,1,0)
tables['hhea']=pack('IhhhHhhhhhhhhhhhH',0x10000,960,0,0,960,0,0,960,1,0,0,0,0,0,0,0,n)
tables['hmtx']=b''.join(pack('Hh',960,0) for _ in glyphs)
maxpts=max(sum(len(c) for c in x) for x in cs);maxcont=max(map(len,cs))
tables['maxp']=pack('I'+'H'*14,0x10000,n,maxpts,maxcont,0,0,2,0,0,0,0,0,0,0,0)
# Format 4 cmap, a contiguous private-use range, followed by required sentinel.
cmap=pack('HHHHHHH',4,32,0,4,4,1,0)+pack('HHH',0xE000+n-2,0xffff,0)+pack('HH',0xE000,0xffff)+pack('hh',0x2001,1)+pack('HH',0,0)
tables['cmap']=pack('HHHHI',0,1,3,1,12)+cmap
names={0:'Copyright Google LLC. Apache License 2.0.',1:'Companion Material Symbols Subset',2:'Light',3:'CompanionMaterialSymbolsSubset-300',4:'Companion Material Symbols Subset Light',5:'Version 1.0',6:'CompanionMaterialSymbolsSubset-Light',13:'Apache License Version 2.0',14:'https://www.apache.org/licenses/LICENSE-2.0'}
records=b'';strings=b''
for k,v in names.items():
    b=v.encode('utf-16-be');records+=pack('HHHHHH',3,1,0x409,k,len(b),len(strings));strings+=b
tables['name']=pack('HHH',0,len(names),6+len(records))+records+strings
tables['post']=pack('IIhhIIIII',0x30000,0,0,0,0,0,0,0,0)
# OS/2 version 0 (78 bytes), unrestricted embedding, weight 300.
os2=bytearray(78)
for offset,fmt,val in [(0,'H',0),(2,'h',960),(4,'H',300),(6,'H',5),(8,'H',0),(62,'H',64),(64,'H',0xE000),(66,'H',0xE000+n-2),(68,'h',960),(70,'h',0),(72,'h',0),(74,'H',960),(76,'H',0)]:struct.pack_into('>'+fmt,os2,offset,val)
os2[58:62]=b'GOOG';tables['OS/2']=bytes(os2)
num=len(tables);power=2**int(math.log2(num));offset=12+16*num
header=pack('IHHHH',0x10000,num,16*power,int(math.log2(num)),16*(num-power));directory=b'';body=b'';offsets={}
for tag,b in sorted(tables.items()):
    offsets[tag]=offset;directory+=pack('4sIII',tag.encode(),checksum(b),offset,len(b));body+=padded(b);offset+=len(padded(b))
font=bytearray(header+directory+body);struct.pack_into('>I',font,offsets['head']+8,(0xb1b0afba-checksum(font))&0xffffffff)
(root/'src/main/res/font/material_symbols_outlined.ttf').write_bytes(font)
print(f'{len(sources)} official glyphs, {len(font)} bytes, checksum {checksum(font):08x}')
