# VillagerKeeper 1.10.0

村人の取引を config.yml の候補からバニラと同じようにランダムで選ばせ、就職した村人がプレイヤー以外の原因で死んだときに復活させる Paper 用プラグインです。
Shopkeepers の店員と Citizens の NPC は処理の対象外です。

## 使い方

1. `VillagerKeeper-1.9.0.jar` をサーバーの `plugins` フォルダに入れる(古い VillagerKeeper の jar は消す)
2. サーバーを起動すると `plugins/VillagerKeeper/config.yml` ができる
3. config.yml を編集して `/vk reload`

1.1.0 以前から更新する場合、古い config.yml は取引の書き方が違うため、いったん削除して新しいものを作り直してください。1.2.0・1.3.0 からの場合も、通貨(currency)と respawn の設定が増えたので作り直しをおすすめします。
1.8.0 からの場合は、config.yml の `trades.default-pick` を 3 にし、`trades.group-bonus` と `custom-items` セクションを足してください(農民・肉屋の候補は新しい config.yml の例を参考に)。既存の村人は、次に取引画面を開いたときに各レベルの取引が 3 つになるまで追加されます。
1.7.0 からの場合は、config.yml に `brew-sell` セクションを足してください(無くても既定値で動きます)。
1.6.0 からの場合は、config.yml の `brew-buy.professions` を消し、買い取るお酒を trades の候補に `buy-brew` で書き直してください(残っていると起動時に警告が出ます)。

## 動き

- 取引: 職業レベルごとの候補から pick 個(既定 3)をランダムに選ぶ。レベルアップで追加、職業ブロックの置き直しで引き直し
- 系統と育ち方: 候補に `group` を書くと、村人がすでに持っている系統の候補が次のレベルで出やすくなる(下の「取引の系統」)
- カスタムアイテム: RecipeManager の料理のような「素材 + 名前 + カスタムモデルデータ」のアイテムを `custom-items` に定義し、`custom:名前:個数` で使える(下の「カスタムアイテム」)
- 登録: 村人は就職した時点で登録され、`plugins/VillagerKeeper/villagers.yml` に保存される。引き直し・レベルアップ・在庫補充のたびに更新
- 復活: 登録済みの村人が、プレイヤー以外の原因(襲撃者・ゾンビ・窒息・void・圧死など)で死ぬと復活する。復活待ちもファイルに保存されるので、サーバーが落ちても次の起動で復活する
- ゾンビ化: バニラどおり。治療すると元の村人(職業・取引・登録)に戻り、治療されないまま倒されたら戻らない
- MythicMobs: 取引のアイテムに `mm:アイテム名:個数` と書ける(MythicMobs が必要)
- Brewery: お酒を `brew:レシピ名:品質` と書いて売らせられる(Brewery・BreweryX・TheBrewingProject のどれか)
- お酒の販売: 取引候補に `sell-brew: レシピ名` と `price: 標準の値段` を書くと、村人ごとにランダムな品質のお酒を売る。値段は品質に応じて標準の 0.7〜2 倍、値引きしても標準の 0.7 倍まで(下の「お酒の販売」)
- お酒の買い取り: 取引候補に `buy-brew: レシピ名` と `reward: 基準の代金` を書くと、取引画面でバニラの取引と同じようにお酒を売れる。代金は品質に応じて基準の 0.1〜2 倍(下の「お酒の買い取り」)
- 値引き: price の取引は、取引画面を開いたときに評判・村の英雄・需要をバニラと同じ式で金額に掛け、通貨アイテムに分け直す
- 通貨: エメラルド(1)・エメラルドブロック(9)・エメラルドペーパー(90)を設定済み。`price: 200` のように金額で書くと、通貨アイテムに自動で分けられる

## 取引の系統(育ち方)

```yaml
trades:
  default-pick: 3
  group-bonus: 4          # 持っている系統の候補は 4 倍選ばれやすい
  professions:
    farmer:
      1:
        trades:
          - price: 2
            sell: "custom:玉子サンド:3"
            group: パン         # 系統
      4:
        trades:
          - price: 9
            sell: "custom:チョココロネ:3"
            group: パン
            follow-only: true   # パンの系統を持っている村人にだけ出る上位品
```

- 新しいレベルの候補を選ぶとき、重み = `weight`(省略時 1)× (村人がすでに持っている系統なら `group-bonus`)で 1 つずつ選ぶ。同じレベルで先に選んだ取引の系統も数に入る
- レベル 1 の最初の引きで方向が決まり、レベルが上がるほどその系統に寄っていく(確定ではないので、ほかの系統も混ざる)
- `follow-only: true` の候補は、その系統をすでに持っている村人にだけ出る。選べる候補が pick より少なければ、そのレベルの取引は少なくなる
- `group` はリストでも書ける(`group: [パン, 野菜料理]`)。どれか 1 つが合えば合っている扱い
- group・weight・follow-only を変えても、すでに選ばれている取引はそのまま(次に選ぶときから効く)
- 同梱の config.yml の農民(パン / 甘味 / 野菜料理 / ジュース)と肉屋(加工肉 / 保存食 / 肉料理 / 酒)が例
- 武器鍛冶(weaponsmith)と防具鍛冶(armorer)の例は系統なし。MythicMobs の装備(3_CraftWeapon / 3_Craft_Equipment)を、レベルが上がるほど上位の素材になるよう並べてある。バニラのエンチャント付き装備(鉄の剣・ダイヤの斧/剣、ダイヤの防具)も候補に入れてある
- ほかの 9 職業(道具鍛冶・司書・製図家・漁師・矢師・聖職者・羊飼い・革細工師・石工)はバニラと同じ取引を書いてある

## エンチャント

```yaml
          - price: 13
            sell: DIAMOND_PICKAXE:1
            random-enchant: 5-19      # バニラと同じランダムなエンチャント。値段にレベルを足す(18〜32)
          - buy: [BOOK:1]
            price: 2
            sell: ENCHANTED_BOOK:1
            random-book: true         # バニラの司書と同じランダムなエンチャントの本
            book-pool: "mending, efficiency"   # 省略時は村人が売れるもの全部
          - buy: [BOOK:1]
            price: 45
            sell: BOOK:1
            enchant: "mending:1"      # 決まったエンチャント(本ならエンチャントの本になる)
```

- ランダムなエンチャントは、その取引が選ばれたときに村人ごとの種を決めて PDC(villagerkeeper:trade_quality)に保存し、取引を引き直すまで同じものを売る
- random-enchant は Paper の ItemFactory#enchantWithLevels(エンチャント台と同じ抽選)。random-book の値段はバニラと同じ式(2 + 3×レベル + 0〜4+10×レベル、宝は 2 倍、64 まで。price に書いた値が 2 の部分)
- 値段の上乗せは price で書いた取引だけに効く
- `random-dye: true` で革の防具をバニラの革細工師と同じランダムな色(2 色の染料を混ぜた色)に染める
- `random-color: true` で白い羊毛・カーペット・ベッド・旗など(`WHITE_` で始まるもの)を、バニラの羊飼いと同じく 16 色のどれかにする

## 探検家の地図

```yaml
          - buy: [COMPASS:1]
            price: 13
            explorer-map: monument    # monument / mansion / trial_chambers など構造物の ID
            max-uses: 12
            price-multiplier: 0.2
```

- バニラの製図家と同じく、取引が選ばれたときに村人の場所から一番近い未探索の構造物を探し(既定 100 チャンク)、印付きの地図を作る。見つからなければその取引は選ばない
- 地図は村人の PDC(villagerkeeper:trade_maps)に保存し、取引を引き直すまで同じ地図を売る。地図の描画と印は Bukkit#createExplorerMap に任せる

## カスタムアイテム

```yaml
custom-items:
  チョココロネ:
    material: PUMPKIN_PIE
    name: "§fチョココロネ§f"   # RecipeManager の @name と同じ文字列
    model: 9                    # @custommodeldata
  ペミカン:
    material: COOKED_MUTTON
    name: "§fペミカン§f"
    model: 1
    lore: ["§3保存と携帯に適した脂肪の塊", "§cゲロの臭いとウンコの味がする"]   # @lore(無ければ省略)
```

- 取引では `sell: "custom:チョココロネ:3"` のように使う(buy にも書ける)
- 名前・説明文は RecipeManager と同じく Bukkit の色コード付き文字列で付けるので、名前・モデル・説明文がぴったり同じなら作業台で作ったものと重なる
- 同梱の config.yml には RecipeManager の `1_Craft_Foods.txt` から写した料理 52 種が入っている

## お酒の販売

```yaml
          - sell-brew: エール    # Brewery のレシピ名(3 つの名前のどれか)かレシピ ID
            price: 9             # 品質 5 のときの値段(エメラルド換算)
            quality: 3-10        # 村人ごとに決める品質の範囲(省略時 1-10)
            max-uses: 8
```

- 品質はその取引が村人に選ばれたときにランダムで決まり、その村人はずっと同じ品質のお酒を売る。職業ブロックの置き直しで取引を引き直すと決め直す
- 値段 = price × 品質倍率(品質 1 で 0.7 倍、品質 5 で 1 倍、品質 10 で 2 倍。間は直線)
- 取引画面では、需要・評判・村の英雄で price の取引と同じように値段が動く。ただし標準の値段(price)の 0.7 倍より安くはならない(brew-sell.min-price-multiplier)
- 品質は村人の PDC(villagerkeeper:trade_quality)に保存し、復活後も同じ
- `sell: "brew:レシピ名:品質"` と `price` で、品質と値段を固定して売ることもできる

## お酒の買い取り

```yaml
trades:
  professions:
    farmer:
      3:
        trades:
          - buy-brew: 白ビール   # Brewery のレシピ名(3 つの名前のどれか)かレシピ ID
            reward: 9            # 品質 5 のときの代金(エメラルド換算)
            max-uses: 12
            xp: 15
```

- 取引の「払うもの」は、お酒と同じ名前・カスタムモデルデータだけを持つポーションです。バニラの取引は払うものに付いているデータだけを比べるので、熟成年数・効果・説明文が違っても同じお酒なら置けます。Brewery の名前(§f で始まる)とモデルは名札や金床では付けられません
- 取引一覧には品質 5(base-quality)の名前とアイコンが出ます。名前とアイコンは品質 3 以下 / 4〜7 / 8 以上で変わるので、お酒を置いた次の tick に、置いたお酒に合わせて取引を作り直し、その品質の代金を「もらうもの」に出します
- 一覧で買い取りの取引を選ぶと、持っているそのお酒(インベントリ上段から、次にホットバー)を取引欄に移します
- 取引が成立する瞬間(Paper の PlayerTradeEvent)に、本物のそのレシピのお酒か、代金が品質どおりかを確かめ、違えば取り消します(名前とモデルを似せた偽物、代金を出し直す前に取った場合など)
- 在庫・在庫補充・村人の経験値・プレイヤーの経験値オーブはバニラの取引そのままです
- 代金は通貨アイテム 1 種類・1 欄で、ちょうど表せない金額は切り下げます(100 → エメラルドブロック 11 個)
- 比べるのはレシピの「品質 4〜7 の名前」です。同じ名前のレシピ(例: 甘酒の 2 つの作り方)は同じお酒として買い取ります
- 同じお酒を売る村人と買い取る村人がいると、村の英雄・評判の割引とボーナスで差額が出ることがあります。買い取りの reward は売り値の半分以下がおすすめです

## レベルアップに必要な経験値

`leveling.xp-to-level` で、村人が各レベルに上がるのに必要な経験値(レベル 1 からの累計)を変えられる。既定値はバニラと同じ 10 / 70 / 150 / 250。`leveling.professions.<職業>` で職業ごとにも変えられる。1 回の取引で村人が得る経験値は、これまでどおり各取引の `xp` で決まる。

```yaml
leveling:
  enabled: true
  xp-to-level:
    2: 20     # 見習い
    3: 140    # 一人前
    4: 300    # 熟練者
    5: 500    # 達人
```

- 本当の経験値は村人に記録し(リスポーンでも引き継ぐ)、バニラの経験値は「今のレベルの中での進み具合」をバニラの目盛りに置き直した値にする。そのため取引画面の経験値バーは設定どおりの割合で出る
- 村人が得る経験値には、評判による倍率(`gossip.xp.villager`)がかかる
- レベルアップは、設定の値に届いた取引のあと、バニラと同じく取引画面を閉じて 2 秒後に起きる(取引の追加・再生の効果もバニラどおり)
- 取引画面を開いたまま続けて取引すると、閉じるまでは経験値バーがバニラの増え方で表示される(開き直すと正しい表示に戻る)
- 値を下げてすでに届いている村人は、次の取引から 1 つずつ上がる。値を上げても今のレベルは下がらない
- 導入前からいる村人は、今のレベルの中での進み具合を保ったまま新しい値に置き直す

## 評判(ゴシップ)

もとは別プラグイン VillagerGossip だったものを統合した。**VillagerGossip の jar はサーバーから外すこと**(入っていると起動時に警告が出る)。設定は config.yml の `gossip`。

- 評判の伝播(`gossip.spread`): プレイヤーの行動で村人の評判が変わると、半径 32 ブロック以内の他の村人の評判も同じだけ上下する
  - 取引(取引の評判 +2)、殴る・撃つ(小さな悪評 +25)、殺すのを見られる(大きな悪評 +25)、ゾンビ村人の治療(大きな好評 +20、小さな好評 +25)
  - 殺害を見ていたバニラの目撃者は二重には下がらない。村人どうしの自然なうわさ話や時間による減少は伝えない
- 取引の経験値(`gossip.xp`): 評判の点数(バニラと同じ式)で倍率が決まる
  - 村人が得る経験値: 良い状態 100% / 評判 0 で 100% / 悪い状態 1%
  - プレイヤーが得る経験値: 良い状態 300% / 評判 0 で 100% / 悪い状態 50%
  - 良い状態 = 評判 100 以上、悪い状態 = -100 以下(ゴーレムが襲ってくる値)。その間は直線で変わる(評判 50 ならプレイヤーは 200%)
  - 小数は確率で丸めるので、平均すると倍率どおりになる
- `/vk info` で、見ている村人からの評判・今の倍率・レベルの進み具合を確認できる
- 評判は取引の値段(price の取引・お酒の買い取り)にもバニラどおり効くので、伝播で周りの村人の値段も動く

### Jobs Reborn との連携(`gossip.jobs`)

Jobs が入っていれば自動で連携する(Jobs の jar はビルドに不要。入っていなければ何もしない)。

- 評判で Jobs の取引報酬を増減: 村人との取引(Jobs の VTrade)で Jobs が払うお金・職業経験値・ポイントに、その村人からの評判の倍率を掛ける(既定: 良い状態 150% / 評判 0 で 100% / 悪い状態 50%)
- Jobs レベルで取引の経験値にボーナス: `level-bonus.jobs` に書いた Jobs の職業(同梱の設定では 農民・錬金術師・ホモビ)のレベルが高いほど、村人・プレイヤーが取引で得る経験値が増える(倍率 = 1 + per-level × レベル、max まで。評判の倍率に掛け算)。複数の職業に就いていれば一番高いレベルを使う。jobs が空なら使わない
- Jobs の VTrade の報酬は取引の成立で出るので、経験値の処理を VillagerKeeper が受け持っても、Jobs の報酬はこれまでどおり出る

## Excel での管理

`docs/VillagerKeeper_取引設定.xlsx` に、13 職業の取引候補・カスタムアイテム・全体設定をシートごとにまとめてある。Excel を編集し、AI に config.yml へ反映してもらう運用(プラグインは Excel を読まない。config.yml が正本)。各取引シートの 2 行目が config.yml のキー名。13 職業すべて config.yml に入っている。`docs/gen_trades_xlsx.py` は config.yml から Excel を作り直すスクリプト。

## コマンド

- `/vk reload` 設定の再読み込み
- `/vk status` 状態の表示(取引を差し替える職業・買い取るお酒・登録数・復活待ち数)
- `/vk info` 見ている村人からの評判・取引の経験値の倍率・レベルの進み具合
- `/vk save` villagers.yml を今すぐ保存

## ビルド

Java 21 と Maven を入れた状態で、このフォルダで次を実行します。

```
mvn package
```

`target/VillagerKeeper-1.10.0.jar` ができます。pom.xml の `paper.version` はサーバーのバージョンに合わせてください。

## フォルダ構成

```
VillagerKeeper/
  pom.xml
  src/main/java/com/example/villagerkeeper/
    VillagerKeeperPlugin.java   起動・停止、設定の再読み込み
    ItemResolver.java           アイテム名(バニラ・MythicMobs・Brewery・custom-items)を ItemStack にする
    Currency.java               通貨の価値と、金額を通貨アイテムに分ける処理
    Pricing.java                評判・村の英雄・需要の値動き(バニラの式を金額で計算)
    BrewSupport.java            Brewery 系プラグインでお酒を作る・お酒のレシピと品質を読む
    BrewBuyManager.java         お酒の買い取り(取引画面の中で品質に応じた代金を出す・成立前に確かめる)
    TradeSession.java           取引画面を開いている間の取引(閉じたときに元に戻す)
    TradeManager.java           取引候補の読み込み、ランダム選択、村人の取引の作り直し
    TradeListener.java          就職・職業喪失・レベルアップ・在庫補充・右クリック・取引画面の処理
    LevelManager.java           取引の経験値とレベルアップ(leveling・評判による倍率)
    GossipSettings.java         評判の設定(伝播・経験値の倍率)
    GossipSpreader.java         評判を半径内の村人に伝える
    Rep.java                    村人の評判の読み書き
    JobsBridge.java             Jobs Reborn との連携(評判で取引報酬を増減・Jobs レベルのボーナス)
    VillagerState.java          村人 1 体の状態(保存と復元)
    VillagerStore.java          villagers.yml への登録・復活待ちの保存
    RespawnManager.java         死亡・変身イベントとリスポーン
    NpcFilter.java              Shopkeepers / Citizens の NPC 判定
    KeeperCommand.java          /vk コマンド
  src/main/resources/
    plugin.yml
    config.yml
```
