from __future__ import annotations

"""
Built-in battle-tested operational navigation guides for high-frequency third-party Android apps.

Injected ON DEMAND into `AgenticMobileHandler` ONLY when the device's live foreground `obs.pkg`
matches the target app, delivering zero-token-waste cross-app accuracy.
"""

BUILTIN_APP_GUIDES: dict[str, list[str]] = {
    "com.tencent.mm": [
        "【微信导航与无障碍补盲】微信常屏蔽原生无障碍树，若节点列表中带有 `<ocr>` 标记的文字由端侧离线中文 OCR 实时识别，可直接用 `click_node(selector={\"node_id\": id})` 或 `text_contains` 点击！底部 4 个主 Tab 依次为：微信(约x=125,y=945)、通讯录(x=375,y=945)、发现(x=625,y=945)、我(x=875,y=945)；顶部右上角搜索放大镜约在 (x=835,y=78)。",
        "【微信聊天输入与发送】底部若显示「按住 说话」请先点左下角键盘切换图标(约x=65,y=948)；进入文字输入态后调用 `set_text(x=420,y=948,text=...,clear_first=false,submit=false)`，填完后明确点击右下角「发送」按钮，切勿依赖回车发送；采集长会话或公众号列表可使用 `read_list` 一步翻页去重。",
    ],
    "com.eg.android.AlipayGphone": [
        "【支付宝导航】首页顶部为全局搜索框(约y=115)，找小程序/出行/生活缴费/账单优先点顶部搜索框直接输入名称跳转，比在九宫格翻找更稳；底部 Tab 为：首页、理财、消息、我的。",
        "【支付宝安全边界】进入付款码、收银台密码框或人脸核身页会触发 `FLAG_SECURE` 或安全门禁，严禁盲猜密码坐标，系统会自动转 `human_intervention` 由人工确认。",
    ],
    "com.ss.android.ugc.aweme": [
        "【抖音全屏流与导航】首页为全屏自动播放视频流，右上角为搜索放大镜(约x=920,y=82)，底部 5 个 Tab 为：首页、朋友/商城、+号拍摄(勿误点)、消息、我；若出现「青少年模式」或升级弹窗优先点「我知道了/以后再说」。",
        "【抖音防拦截技巧】全屏视频层有时吞掉软件点击，若点击底部 Tab 或右侧点赞/评论图标一次未生效，下一步指定 `executor=\"esp32\"` 走物理蓝牙触控；读取私信或评论列表可用 `read_list`。",
    ],
    "com.xingin.xhs": [
        "【小红书双列瀑布流】首页为双列图文/视频笔记卡片，右上角为搜索按钮(约x=920,y=85)，点击卡片标题或封面进入详情；图文笔记内部左右滑动图片请用水平 `swipe_coord(x1=850,y1=450,x2=150,y2=450)`，展开评论区在页面下半部上滑。",
        "【小红书搜索与采集】搜索结果页顶部可切换「全部/图文/视频/用户」及「筛选(最热/最新)」；批量提取笔记标题与点赞数优先使用 `read_list(max_scrolls=4)`。",
    ],
    "com.taobao.taobao": [
        "【淘宝防误触与搜索】冷启动开屏广告切勿滑动（防触发摇一摇/滑动跳转），等待或点右上角「跳过」；首页活动红包弹窗点外圈关闭叉号；找商品直接点顶部搜索栏输入关键词并点右侧「搜索」。",
        "【淘宝规格与比价】商品详情页点「加入购物车/领券购买」会弹出底部 SKU 规格层（`win=\"dialog\"`），必须选齐颜色/尺码等未选中项；列表比价优先用 `read_list` 精确刹停采集价格与销量，遇到收银台提交订单交由安全门禁人工确认。",
    ],
    "com.jingdong.app.mall": [
        "【京东搜索与筛选】首页顶部搜索框直达商品检索，结果页常用筛选项包括「京东物流/自营/销量/价格」；商品详情页领券弹窗关闭按钮通常在浮层右上角，采集多屏商品或订单记录使用 `read_list`。",
    ],
    "com.sankuai.meituan": [
        "【美团点餐与团购】注意核对顶部当前定位地址；外卖店铺页采用「左侧分类栏(x<240) + 右侧菜品列表(x>260)」双栏布局——滚动右侧菜品时请指定 `swipe_coord(x1=620,y1=760,x2=620,y2=280)` 避免滚到左侧分类栏！",
    ],
    "com.xunmeng.pinduoduo": [
        "【拼多多高频弹窗处理】进入首页或商品页常连续弹出转盘抽奖/免单/优惠券模态框，务必先寻找弹窗右上角、正下方圆形 `×` 关闭按钮或 `global_action(back)` 关闭弹窗，切勿点击弹窗中央诱导按钮。",
    ],
    "com.taobao.idlefish": [
        "【闲鱼检索与沟通】搜索后可在筛选栏勾选「新发布/个人闲置」过滤商家引流帖；商品详情页右下角「我想要」进入卖家私聊，发消息前先核对标价与邮费信息写入 `memory_patch`。",
    ],
    "com.autonavi.minimap": [
        "【高德地图路线与缩放】优先使用 `open_uri` (`androidamap://...`) 或点击首页底部搜索抽屉输入目的地，点「路线」后顶部可切换「驾车/打车/公交地铁/骑行/步行」；缩放底图用 `pinch(direction=\"in\"|\"out\")`，不要在地图画布上普通上下滑以免误移视野。",
    ],
    "ctrip.android.view": [
        "【携程日期与预订】选择入住/出发日期时在弹出的日历层依次点击起止日期数字，若底部有「完成/确定」按钮需点击确认生效；核对房型/航班退改规则后再停在订单确认前。",
    ],
    "com.android.settings": [
        "【系统设置快速定位】优先点击设置首页顶部的「搜索设置项」输入框直接检索目标功能名；长菜单翻找时使用 `scroll_node(direction=\"down\", precise=true)` 或 `read_list` 防止惯性滑过目标项。",
    ],
}


def get_dynamic_app_guide(pkg: str | None) -> list[str]:
    """Returns built-in operational navigation tips for the given Android package name."""
    if not pkg:
        return []
    return list(BUILTIN_APP_GUIDES.get(pkg.strip(), ()))
