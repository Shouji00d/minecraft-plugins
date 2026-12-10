# VillagerKeeper 1.8.0

村人の取引を config.yml の候補からバニラと同じようにランダムで選ばせ、就職した村人がプレイヤー以外の原因で死んだときに復活させる Paper 用プラグインです。
Shopkeepers の店員と Citizens の NPC は処理の対象外です。

## 使い方

1. `VillagerKeeper-1.8.0.jar` をサーバーの `plugins` フォルダに入れる(古い VillagerKeeper の jar は消す)
2. サーバーを起動すると `plugins/VillagerKeeper/config.yml` ができる
3. config.yml を編集して `/vk reload`

1.1.0 以前から更新する場合、古い config.yml は取引の書き方が違うため、いったん削除して新しいものを作り直してください。1.2.0・1.3.0 からの場合も、通貨(currency)と respawn の設定が増えたので作り直しをおすすめします。
1.7.0 からの場合は、config.yml に `brew-sell` セクションを足してください(無くても既定値で動きます)。
1.6.0 からの場合は、config.yml の `brew-buy.professions` を消し、買い取るお酒を trades の候補に `buy-brew` で書き直してください(残っていると起動時に警告が出ます)。

## 動き

- 取引: 職業レベルごとの候補から pick 個(既定 2)をランダムに選ぶ。レベルアップで追加、職業ブロックの置き直しで引き直し
- 登録: 村人は就職した時点で登録され、`plugins/VillagerKeeper/villagers.yml` に保存される。引き直し・レベルアップ・在庫補充のたびに更新
- 復活: 登録済みの村人が、プレイヤー以外の原因(襲撃者・ゾンビ・窒息・void・圧死など)で死ぬと復活する。復活待ちもファイルに保存されるので、サーバーが落ちても次の起動で復活する
- ゾンビ化: バニラどおり。治療すると元の村人(職業・取引・登録)に戻り、治療されないまま倒されたら戻らない
- MythicMobs: 取引のアイテムに `mm:アイテム名:個数` と書ける(MythicMobs が必要)
- Brewery: お酒を `brew:レシピ名:品質` と書いて売らせられる(Brewery・BreweryX・TheBrewingProject のどれか)
- お酒の販売: 取引候補に `sell-brew: レシピ名` と `price: 標準の値段` を書くと、村人ごとにランダムな品質のお酒を売る。値段は品質に応じて標準の 0.7〜2 倍、値引きしても標準の 0.7 倍まで(下の「お酒の販売」)
- お酒の買い取り: 取引候補に `buy-brew: レシピ名` と `reward: 基準の代金` を書くと、取引画面でバニラの取引と同じようにお酒を売れる。代金は品質に応じて基準の 0.1〜2 倍(下の「お酒の買い取り」)
- 値引き: price の取引は、取引画面を開いたときに評判・村の英雄・需要をバニラと同じ式で金額に掛け、通貨アイテムに分け直す
- 通貨: エメラルド(1)・エメラルドブロック(9)・エメラルドペーパー(90)を設定済み。`price: 200` のように金額で書くと、通貨アイテムに自動で分けられる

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

## コマンド

- `/vk reload` 設定の再読み込み
- `/vk status` 状態の表示(取引を差し替える職業・買い取るお酒・登録数・復活待ち数)
- `/vk save` villagers.yml を今すぐ保存

## ビルド

Java 21 と Maven を入れた状態で、このフォルダで次を実行します。

```
mvn package
```

`target/VillagerKeeper-1.8.0.jar` ができます。pom.xml の `paper.version` はサーバーのバージョンに合わせてください。

## フォルダ構成

```
VillagerKeeper/
  pom.xml
  src/main/java/com/example/villagerkeeper/
    VillagerKeeperPlugin.java   起動・停止、設定の再読み込み
    ItemResolver.java           アイテム名(バニラ・MythicMobs・Brewery)を ItemStack にする
    Currency.java               通貨の価値と、金額を通貨アイテムに分ける処理
    Pricing.java                評判・村の英雄・需要の値動き(バニラの式を金額で計算)
    BrewSupport.java            Brewery 系プラグインでお酒を作る・お酒のレシピと品質を読む
    BrewBuyManager.java         お酒の買い取り(取引画面の中で品質に応じた代金を出す・成立前に確かめる)
    TradeSession.java           取引画面を開いている間の取引(閉じたときに元に戻す)
    TradeManager.java           取引候補の読み込み、ランダム選択、村人の取引の作り直し
    TradeListener.java          就職・職業喪失・レベルアップ・在庫補充・右クリック・取引画面の処理
    VillagerState.java          村人 1 体の状態(保存と復元)
    VillagerStore.java          villagers.yml への登録・復活待ちの保存
    RespawnManager.java         死亡・変身イベントとリスポーン
    NpcFilter.java              Shopkeepers / Citizens の NPC 判定
    KeeperCommand.java          /vk コマンド
  src/main/resources/
    plugin.yml
    config.yml
```
