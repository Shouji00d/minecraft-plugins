import yaml,re,sys,glob
from openpyxl import Workbook
from openpyxl.styles import Font,PatternFill,Alignment,Border,Side
from openpyxl.worksheet.datavalidation import DataValidation
cfg=yaml.safe_load(open(sys.argv[1],encoding='utf-8'))
mmdir=sys.argv[2]; out=sys.argv[3]
# MM display names
mm={}
for f in glob.glob(mmdir+'/*.yml'):
    cur=None
    for line in open(f,encoding='utf-8',errors='replace'):
        m=re.match(r'^([A-Za-z0-9_]+):\s*$',line)
        if m: cur=m.group(1); continue
        m=re.match(r'^\s+Display:\s*(.*)',line)
        if m and cur and cur not in mm: mm[cur]=re.sub(r'[&§].','',m.group(1).strip().strip("'\""))
PROFS=[("farmer","農民"),("fisherman","漁師"),("butcher","肉屋"),("shepherd","羊飼い"),("fletcher","矢師"),("librarian","司書"),("cartographer","製図家"),("cleric","聖職者"),("armorer","防具鍛冶"),("weaponsmith","武器鍛冶"),("toolsmith","道具鍛冶"),("leatherworker","革細工師"),("mason","石工")]
BLOCK={"farmer":"コンポスター","fisherman":"樽","butcher":"燻製器","shepherd":"機織り機","fletcher":"矢細工台","librarian":"書見台","cartographer":"製図台","cleric":"醸造台","armorer":"溶鉱炉","weaponsmith":"砥石","toolsmith":"鍛冶台","leatherworker":"大釜","mason":"石切台"}
# vanilla: (level, buy list, sell, max-uses, xp)
def B(item,uses,xp): return ([item],"EMERALD:1",uses,xp,{})
def S(price_e,item,uses,xp,extra=None,mult=None): return ([f"EMERALD:{price_e}"]+([extra] if extra else []),item,uses,xp,{"mult":mult} if mult else {})
def DY(price_e,item,uses,xp): return ([f"EMERALD:{price_e}"],item,uses,xp,{"random-dye":"○","mult":0.2,"memo":"バニラ: ランダムな色に染めた革装備"})
def MAP(price_e,struct,xp,jp): return ([f"EMERALD:{price_e}","COMPASS:1"],None,12,xp,{"explorer-map":struct,"mult":0.2,"memo":f"バニラ: {jp}(近くに未探索のものが無ければ出ない)"})
def RE(base,item,uses,xp): return ([],item,uses,xp,{"price":base,"random-enchant":"5-19","mult":0.2,"memo":f"バニラ: {base} + エンチャントレベル(5〜19)"})
def BOOK(xp): return (["BOOK:1"],"ENCHANTED_BOOK:1",12,xp,{"price":2,"random-book":"○","mult":0.2,"memo":"バニラ: ランダムなエンチャントの本(2 + 3×レベル + ランダム、宝は 2 倍、64 まで)"})
V={
"fisherman":{1:[B("STRING:20",16,2),B("COAL:10",16,2),S(1,"COOKED_COD:6",16,1,"COD:6"),S(3,"COD_BUCKET:1",16,1)],2:[B("COD:15",16,10),S(1,"COOKED_SALMON:6",16,5,"SALMON:6"),S(2,"CAMPFIRE:1",12,5)],3:[B("SALMON:13",16,20),RE(3,"FISHING_ROD:1",3,10)],4:[B("TROPICAL_FISH:6",12,30)],5:[B("PUFFERFISH:4",12,30),B("OAK_BOAT:1",12,30)]},
"shepherd":{1:[B("WHITE_WOOL:18",16,2),B("BROWN_WOOL:18",16,2),B("BLACK_WOOL:18",16,2),B("GRAY_WOOL:18",16,2),S(2,"SHEARS:1",12,1)],2:[B("WHITE_DYE:12",16,10),B("GRAY_DYE:12",16,10),B("BLACK_DYE:12",16,10),B("LIGHT_BLUE_DYE:12",16,10),B("LIME_DYE:12",16,10),S(1,"WHITE_WOOL:1",16,5),S(1,"WHITE_CARPET:4",16,5)],3:[B("RED_DYE:12",16,20),B("LIGHT_GRAY_DYE:12",16,20),B("PINK_DYE:12",16,20),B("YELLOW_DYE:12",16,20),B("ORANGE_DYE:12",16,20),S(3,"WHITE_BED:1",12,10)],4:[B("BROWN_DYE:12",16,30),B("PURPLE_DYE:12",16,30),B("BLUE_DYE:12",16,30),B("GREEN_DYE:12",16,30),B("MAGENTA_DYE:12",16,30),B("CYAN_DYE:12",16,30),S(3,"WHITE_BANNER:1",12,15)],5:[S(2,"PAINTING:3",12,30)]},
"fletcher":{1:[B("STICK:32",16,2),S(1,"ARROW:16",12,1),S(1,"FLINT:10",12,1,"GRAVEL:10")],2:[B("FLINT:26",12,10),S(2,"BOW:1",12,5)],3:[B("STRING:14",16,20),S(3,"CROSSBOW:1",12,10)],4:[B("FEATHER:24",16,30),RE(2,"BOW:1",3,15)],5:[B("TRIPWIRE_HOOK:8",12,30),RE(3,"CROSSBOW:1",3,15)]},
"librarian":{1:[B("PAPER:24",16,2),S(9,"BOOKSHELF:1",12,1),BOOK(1)],2:[B("BOOK:4",12,10),S(1,"LANTERN:1",12,5),BOOK(5)],3:[B("INK_SAC:5",12,20),S(1,"GLASS:4",12,10),BOOK(10)],4:[B("WRITABLE_BOOK:1",12,30),S(5,"CLOCK:1",12,15),S(4,"COMPASS:1",12,15),BOOK(15)],5:[S(20,"NAME_TAG:1",12,30)]},
"cartographer":{1:[B("PAPER:24",16,2),S(7,"MAP:1",12,1)],2:[B("GLASS_PANE:11",16,10),MAP(13,"monument",5,"海底神殿の探検家の地図")],3:[B("COMPASS:1",12,20),MAP(14,"mansion",10,"森の洋館の探検家の地図"),MAP(12,"trial_chambers",10,"試練の間の探検家の地図")],4:[S(7,"ITEM_FRAME:1",12,15),S(3,"WHITE_BANNER:1",12,15)],5:[S(8,"GLOBE_BANNER_PATTERN:1",12,30)]},
"cleric":{1:[B("ROTTEN_FLESH:32",16,2),S(1,"REDSTONE:2",12,1)],2:[B("GOLD_INGOT:3",12,10),S(1,"LAPIS_LAZULI:1",12,5)],3:[B("RABBIT_FOOT:2",12,20),S(4,"GLOWSTONE:1",12,10)],4:[B("TURTLE_SCUTE:4",12,30),B("GLASS_BOTTLE:9",12,30),S(5,"ENDER_PEARL:1",12,15)],5:[B("NETHER_WART:22",12,30),S(3,"EXPERIENCE_BOTTLE:1",12,30)]},
"toolsmith":{1:[B("COAL:15",16,2),S(1,"STONE_AXE:1",12,1,mult=0.2),S(1,"STONE_SHOVEL:1",12,1,mult=0.2),S(1,"STONE_PICKAXE:1",12,1,mult=0.2),S(1,"STONE_HOE:1",12,1,mult=0.2)],2:[B("IRON_INGOT:4",12,10),S(36,"BELL:1",12,5,mult=0.2)],3:[B("FLINT:30",12,20),RE(1,"IRON_AXE:1",3,10),RE(2,"IRON_SHOVEL:1",3,10),RE(3,"IRON_PICKAXE:1",3,10),S(4,"DIAMOND_HOE:1",3,10,mult=0.2)],4:[B("DIAMOND:1",12,30),RE(12,"DIAMOND_AXE:1",3,15),RE(5,"DIAMOND_SHOVEL:1",3,15)],5:[RE(13,"DIAMOND_PICKAXE:1",3,30)]},
"leatherworker":{1:[B("LEATHER:6",16,2),DY(3,"LEATHER_LEGGINGS:1",12,1),DY(7,"LEATHER_CHESTPLATE:1",12,1)],2:[B("FLINT:26",12,10),DY(5,"LEATHER_HELMET:1",12,5),DY(4,"LEATHER_BOOTS:1",12,5)],3:[B("RABBIT_HIDE:9",12,20),DY(7,"LEATHER_CHESTPLATE:1",12,10)],4:[B("TURTLE_SCUTE:4",12,30),DY(6,"LEATHER_HORSE_ARMOR:1",12,15)],5:[DY(5,"LEATHER_HELMET:1",12,30),S(6,"SADDLE:1",12,30,mult=0.2)]},
"mason":{1:[B("CLAY_BALL:10",16,2),S(1,"BRICK:10",16,1)],2:[B("STONE:20",16,10),S(1,"CHISELED_STONE_BRICKS:4",16,5)],3:[B("GRANITE:16",16,20),B("ANDESITE:16",16,20),B("DIORITE:16",16,20),S(1,"POLISHED_ANDESITE:4",16,10),S(1,"POLISHED_DIORITE:4",16,10),S(1,"POLISHED_GRANITE:4",16,10),S(1,"DRIPSTONE_BLOCK:4",16,10)],4:[B("QUARTZ:12",12,30),S(1,"WHITE_TERRACOTTA:1",12,15),S(1,"WHITE_GLAZED_TERRACOTTA:1",12,15)],5:[S(1,"QUARTZ_PILLAR:1",12,30),S(1,"QUARTZ_BLOCK:1",12,30)]},
}
VNOTE={"fisherman":"","fletcher":"バニラの効果付きの矢(Lv5)は入れていません","librarian":"","cartographer":"","toolsmith":"","leatherworker":"","cleric":"","shepherd":"バニラでは色がランダム(羊毛・ベッド・旗など)。ここでは白で代表させています","mason":""}
COLS=[("レベル","level",7),("選ぶ数","pick",7),("払う1","buy[0]",24),("払う2","buy[1]",18),("値段","price",7),("もらう","sell",30),("報酬","reward",7),("お酒を売る","sell-brew",14),("お酒を買い取る","buy-brew",14),("品質","quality",7),("エンチャント","enchant",20),("ランダムエンチャント","random-enchant",10),("ランダム本","random-book",8),("本の候補","book-pool",16),("ランダム染色","random-dye",8),("ランダム色","random-color",8),("探検家の地図","explorer-map",14),("在庫","max-uses",7),("経験値","xp",7),("値上がり係数","price-multiplier",9),("系統","group",14),("重み","weight",6),("上位品のみ","follow-only",9),("必ず出る","always",9),("枠","slot",14),("ID","id",14),("バイオーム","biome",18),("重複可否","allow-duplicate",9),("名前・メモ","(メモ・config には書かない)",30)]
hdr_fill=PatternFill("solid",fgColor="305496"); key_fill=PatternFill("solid",fgColor="D9E1F2")
lvfill={1:"FFFFFF",0:"EDF2F9"}
thin=Side(style="thin",color="BFBFBF")
def name_of(spec):
    if not spec: return ""
    s=str(spec); m=re.match(r'(mm|custom):([^:]+)',s)
    if m and m.group(1)=='mm': return mm.get(m.group(2),"")
    if m: return re.sub('§.','',cfg['custom-items'].get(m.group(2),{}).get('name','')) if m.group(2) in cfg['custom-items'] else ""
    m=re.match(r'brew:([^:]+)',s)
    return m.group(1) if m else ""
def setup(ws,title_cols):
    for i,(jp,key,w) in enumerate(title_cols,1):
        c=ws.cell(1,i,jp); c.font=Font(bold=True,color="FFFFFF"); c.fill=hdr_fill; c.alignment=Alignment(horizontal="center",wrap_text=True)
        c=ws.cell(2,i,key); c.font=Font(italic=True,size=9,color="595959"); c.fill=key_fill
        ws.column_dimensions[c.column_letter].width=w
    ws.freeze_panes="C3"; ws.auto_filter.ref=f"A2:{ws.cell(2,len(title_cols)).column_letter}2"
wb=Workbook(); info=wb.active; info.title="説明"
lines=["VillagerKeeper 取引設定(Excel 管理用)","",
"使い方: この Excel を編集 → AI に「この Excel に合わせて config.yml を直して」と頼む。プラグインはこの Excel を直接は読みません(config.yml が本体)。","",
"シート:","  職業一覧 … 13 職業と、いま config.yml に入っているか","  全体設定 … 選ぶ数の既定値・系統の倍率・通貨","  カスタムアイテム … custom:名前 で使う RecipeManager などのアイテム","  農民〜石工 … 職業ごとの取引候補(1 行 = 1 候補)。行商人 … スポーン時にバニラの取引へ足す候補(レベル欄は空、選ぶ数は最初の行。保存はしない)","",
"取引シートの書き方(1 行目が日本語の見出し、2 行目が config.yml のキー名):",
"  レベル: 1〜5(1=見習い 2=熟練者 3=ベテラン 4=専門家 5=達人)",
"  選ぶ数: そのレベルで選ぶ取引の数。レベルの最初の行にだけ書く。空なら全体設定の既定値(3)",
"  払う1・払う2: プレイヤーが払うアイテム。値段と合わせて 2 欄まで",
"  値段: 払う金額(エメラルド換算。エメラルド=1、ブロック=9、エメラルドペーパー=90)。自動で通貨アイテムに分ける",
"  もらう: プレイヤーがもらうアイテム。報酬: もらう金額(エメラルド換算)。どちらか一方",
"  お酒を売る: Brewery のレシピ名(値段は品質 5 のときの値段、品質は「4-10」のような範囲)",
"  お酒を買い取る: Brewery のレシピ名(報酬は品質 5 のときの代金。払う・もらうは空)",
"  エンチャント: 決まったエンチャント。英語の ID:レベル を , 区切り(例 efficiency:5, unbreaking:3)。BOOK に付けるとエンチャントの本になる",
"  ランダムエンチャント: 5-19 のように書くと、バニラと同じレベルのランダムなエンチャントを付け、値段にそのレベルを足す",
"  ランダム本: ○ でバニラの司書と同じランダムなエンチャントの本(値段は 2 を書くとバニラと同じ)。本の候補でエンチャントを絞れる(例 mending, efficiency)",
"  ランダム染色: ○ で革の防具をバニラの革細工師と同じランダムな色に染める",
"  ランダム色: ○ で白い羊毛・カーペット・ベッド・旗など(WHITE_ で始まるもの)を、バニラの羊飼いと同じく 16 色のどれかにする",
"  探検家の地図: 構造物の ID(monument=海底神殿、mansion=森の洋館、trial_chambers=試練の間 など)。村人の近くの未探索の構造物に印を付けた地図を売る。もらうは空でよい",
"  ランダムなエンチャント・色は村人ごとに 1 回決まり、取引を引き直すまで同じ",
"  在庫・経験値・値上がり係数: 空なら 12・2・0.05",
"  系統: 同じ系統を持っている村人ほど次のレベルで出やすい。複数は「パン, 甘味」。上位品のみ: ○ なら、その系統を持つ村人にだけ出る",
"  重み: 選ばれやすさ(空なら 1)。ID: 空でよい(同じ品を 2 回書くときだけ区別用に付ける)。必ず出る: ○ なら必ず選ばれ(選ぶ数に含む)、残りの枠をほかの候補からランダムに選ぶ。枠: 同じ枠名の候補はそのレベルで 1 つまで(例: 買い取り 1 つ・販売 1 つ)",
"  バイオーム: 書くとそのバイオームの村人にだけ出る候補になる(例 desert、複数は swamp, jungle)",
"  重複可否: ○ なら、同じ品をすでに売り買いしている村人にも二枠目として並ぶ(同じ品の片方に付ければよい。空なら同じ品は 1 つまで)",
"  名前・メモ: 人が読むための欄(MythicMobs の表示名など)。config.yml には書かない","",
"アイテムの書き方: バニラ = 英語の ID と個数(BREAD:6)、MythicMobs = mm:アイテム名:個数、カスタムアイテム = custom:名前:個数、Brewery 品質固定 = brew:レシピ名:品質",
"",f"元にした config.yml: VillagerKeeper 1.11.0"]
for i,l in enumerate(lines,1): info.cell(i,1,l)
info["A1"].font=Font(bold=True,size=14); info.column_dimensions["A"].width=120
# 職業一覧
ws=wb.create_sheet("職業一覧")
for i,h in enumerate(["シート","英語名","職業ブロック","config.yml の状態","メモ"],1):
    c=ws.cell(1,i,h); c.font=Font(bold=True,color="FFFFFF"); c.fill=hdr_fill
profcfg=cfg['trades']['professions']
for r,(k,jp) in enumerate(PROFS,2):
    st="設定済み" if k in profcfg else "未設定(ゲーム内はバニラのまま)。シートはバニラ相当の下書き"
    ws.append([jp,k,BLOCK[k],st,VNOTE.get(k,"") if k not in profcfg else ""])
for col,w in zip("ABCDE",[12,14,14,48,50]): ws.column_dimensions[col].width=w
# 全体設定
ws=wb.create_sheet("全体設定")
ws.append(["項目","config.yml のキー","値","説明"])
for c in ws[1]: c.font=Font(bold=True,color="FFFFFF"); c.fill=hdr_fill
t=cfg['trades']
ws.append(["取引の差し替え","trades.enabled",t['enabled'],"false にすると全職業バニラ"])
ws.append(["選ぶ数の既定値","trades.default-pick",t['default-pick'],"選ぶ数を書かなかったレベルで選ぶ数"])
ws.append(["系統の倍率","trades.group-bonus",t['group-bonus'],"持っている系統の候補が何倍選ばれやすいか"])
for k,v in (t.get('group-split') or {}).items():
    jp=dict(PROFS).get(k,k)
    ws.append([f"{jp}の既定の系統",f"trades.group-split.{k}.default-group",v.get('default-group'),f"{jp}は系統を混ぜない。最初に決まった系統と、この系統だけが出る"])
    ws.append([f"{jp}の系統の倍率",f"trades.group-split.{k}.bonus",v.get('bonus'),f"{jp}で、決まった系統が既定の系統の何倍選ばれやすいか"])
ws.append(["スポナー対策","trades.protect-spawners",t.get('protect-spawners',True),"村人・行商人から買ったスポーンエッグをスポナーに使えなくする"])
for u in cfg['currency']['units']:
    ws.append(["通貨","currency.units",u['item'],f"価値 {u['value']}(エメラルド換算)"])
for col,w in zip("ABCD",[16,22,24,50]): ws.column_dimensions[col].width=w
# カスタムアイテム
ws=wb.create_sheet("カスタムアイテム")
cc=[("名前(custom:名前)","key",22),("素材","material",16),("表示名","name",26),("モデル","model",8),("説明文(複数は | 区切り)","lore",60),("頭のテクスチャ(Value)","texture",40)]
setup(ws,cc)
for k,v in cfg['custom-items'].items():
    ws.append([k,v.get('material'),v.get('name'),v.get('model'),"|".join(v.get('lore',[]) or []),v.get('texture')])
# 職業シート
def row_from(lv,pick,t):
    buy=t.get('buy',[]) or []
    if not isinstance(buy,list): buy=[buy]
    g=t.get('group'); g=", ".join(g) if isinstance(g,list) else g
    item=t.get('sell') or (buy[-1] if buy and not t.get('price') and t.get('sell') is None else None)
    memo=" / ".join(x for x in [name_of(t.get('sell')),name_of(buy[0] if buy else None)] if x)
    if not memo:
        if t.get('random-enchant'): memo=f"ランダムなエンチャント(値段 {t.get('price')} + レベル)"
        elif t.get('random-book'): memo="ランダムなエンチャントの本"
        elif t.get('random-dye'): memo="ランダムな色に染めた革装備"
        elif t.get('random-color'): memo="色は村人ごとにランダム"
        elif t.get('explorer-map'): memo="探検家の地図(近くに未探索の構造物が無ければ出ない)"
    return [lv,pick,buy[0] if len(buy)>0 else None,buy[1] if len(buy)>1 else None,t.get('price'),t.get('sell'),t.get('reward'),t.get('sell-brew'),t.get('buy-brew'),t.get('quality'),t.get('enchant'),t.get('random-enchant'),"○" if t.get('random-book') else None,t.get('book-pool'),"○" if t.get('random-dye') else None,"○" if t.get('random-color') else None,t.get('explorer-map'),t.get('max-uses'),t.get('xp'),t.get('price-multiplier'),g,t.get('weight'),"○" if t.get('follow-only') else None,"○" if t.get('always') else None,t.get('slot'),t.get('id'),", ".join(t['biome']) if isinstance(t.get('biome'),list) else t.get('biome'),"○" if t.get('allow-duplicate') else None,memo or None]
for k,jp in PROFS:
    ws=wb.create_sheet(jp); setup(ws,COLS)
    rows=[]
    if k in profcfg:
        for lv,sec in sorted(profcfg[k].items()):
            trades=sec['trades'] if isinstance(sec,dict) else sec
            pick=sec.get('pick') if isinstance(sec,dict) else None
            for i,t in enumerate(trades): rows.append(row_from(lv,pick if i==0 else None,t))
    else:
        for lv,lst in V[k].items():
            for buy,sell,uses,xp,ex in lst:
                mult=ex.get("mult",0.05)
                rows.append([lv,None,buy[0] if buy else None,buy[1] if len(buy)>1 else None,ex.get("price"),sell,None,None,None,None,None,ex.get("random-enchant"),ex.get("random-book"),None,ex.get("random-dye"),None,ex.get("explorer-map"),uses,xp,mult,None,None,None,None,None,None,None,None,ex.get("memo","バニラ")])
    for r in rows: ws.append(r)
    for row in ws.iter_rows(min_row=3):
        lv=row[0].value or 1
        for c in row:
            c.fill=PatternFill("solid",fgColor=lvfill[lv%2]); c.border=Border(bottom=thin)
    dv=DataValidation(type="whole",operator="between",formula1="1",formula2="5",allow_blank=True); ws.add_data_validation(dv); dv.add("A3:A500")
    dv2=DataValidation(type="list",formula1='"○"',allow_blank=True); ws.add_data_validation(dv2); dv2.add("W3:W500"); dv2.add("X3:X500"); dv2.add("M3:M500"); dv2.add("O3:O500"); dv2.add("P3:P500"); dv2.add("AB3:AB500")
# 行商人(trades.wandering-trader): スポーン時にバニラの取引へ足す候補。保存はしない
ws=wb.create_sheet("行商人"); setup(ws,COLS)
wt=(cfg['trades'].get('wandering-trader') or {})
for i,t in enumerate(wt.get('trades') or []): ws.append(row_from(None,wt.get('pick') if i==0 else None,t))
wb.save(out); print("ok",out)
