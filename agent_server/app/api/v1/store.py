from __future__ import annotations

import secrets
from datetime import datetime, timezone
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.auth import get_current_user, get_db_session
from app.db.models import LedgerEntry, StoreOrder, User, utcnow
from app.services.unihub_client import UniHubClient, UniHubError, sanitize_upstream_message
from app.services.wallet_ledger import credit_available, ensure_wallet
from app.services.wechat_cs_engine import ensure_wechat_cs_subscription

router = APIRouter(prefix="/api/v1/store", tags=["touchlink-store"])


STORE_CATEGORIES: list[dict[str, str]] = [
    {
        "id": "service_sub",
        "name": "官方服务订阅",
        "subtitle": "订阅微信智能客服等官方服务：含专属 MCP 接入与官方 24h 托管 Agent",
    },
    {
        "id": "bounty_fund",
        "name": "任务悬赏金",
        "subtitle": "用于发布公开/众包任务与赏金托管，未成交随时退回",
    },
    {
        "id": "ai_token",
        "name": "AI Token 算力包",
        "subtitle": "驱动云端视觉识图（SoM）、视频号摘要与自主探索大脑",
    },
    {
        "id": "hardware",
        "name": "官方 ESP32 硬件",
        "subtitle": "物理级蓝牙 HID 执行器 · 背面二维码一扫即连蓝牙与 Wi-Fi",
    },
]

STORE_CATALOG: list[dict[str, Any]] = [
    # 0. Official Managed Service Subscriptions (官方服务订阅)
    {
        "sku_id": "tl_svc_wechat_cs_mcp",
        "category": "service_sub",
        "name": "微信客服 · MCP 接入版 (月付)",
        "badge": "开发者",
        "price_cents": 9900,
        "original_price_cents": 12900,
        "grant_bounty_cents": 0,
        "grant_tokens": 500000,
        "service_code": "wechat_cs",
        "service_days": 30,
        "highlight": "专属 /mcp/wechat-cs 通道 + 30 天使用权",
        "description": "提供专属微信客服 MCP 服务与云端话术/动作规则库，让你自己的智能体（SuperWagie / Claude / Dify / Coze）直接驱动真机操作微信接待客户。",
        "features": ["专属 /mcp/wechat-cs 8 大微信客服工具", "Server 页面可视化配置话术与动作规则", "App 一键绑定客服微信号与 ESP32 硬件"],
        "requires_shipping": False,
    },
    {
        "sku_id": "tl_svc_wechat_cs_managed",
        "category": "service_sub",
        "name": "微信客服 · 官方全托管版 (月付)",
        "badge": "推荐",
        "price_cents": 19900,
        "original_price_cents": 25900,
        "grant_bounty_cents": 0,
        "grant_tokens": 3000000,
        "service_code": "wechat_cs",
        "service_days": 30,
        "highlight": "官方客服 Agent 24h 值守 + MCP 接入 + 赠 300 万 Token",
        "description": "无需自建智能体！在手机登录客服微信后，由灵指官方 Agent 按你的话术库与动作规则自动巡检回复、敏感词转人工，同时完整开放 MCP 接入。",
        "features": ["官方 Agent 24h 拟人值守与智能回复", "同时包含 /mcp/wechat-cs 自有 Agent 接入", "附赠 300 万 AI Token 算力包"],
        "requires_shipping": False,
    },
    {
        "sku_id": "tl_svc_wechat_cs_pro_year",
        "category": "service_sub",
        "name": "微信客服 · 企业年付尊享版",
        "badge": "省 ¥589",
        "price_cents": 179900,
        "original_price_cents": 238800,
        "grant_bounty_cents": 0,
        "grant_tokens": 40000000,
        "service_code": "wechat_cs",
        "service_days": 365,
        "highlight": "365 天官方全托管 + MCP 通道 + 赠 4,000 万 Token",
        "description": "面向电商、私域与企业服务团队的年度订阅方案，折合 ¥149.9/月，高额 Token 算力畅享全年拟人客服接待。",
        "features": ["365 天全功能官方 Agent + MCP 接入", "附赠 4,000 万 AI 推理 Token", "支持多规则优先级与转人工审计"],
        "requires_shipping": False,
    },
    # 1. Task Bounty Fund Packs (发任务的钱)
    {
        "sku_id": "tl_bounty_50",
        "category": "bounty_fund",
        "name": "轻享任务金",
        "badge": "入门",
        "price_cents": 5000,
        "original_price_cents": 5000,
        "grant_bounty_cents": 5000,
        "grant_tokens": 0,
        "highlight": "到账 ¥50.00 任务托管金",
        "description": "适合个人发布 10~20 单公开真机采集或核验悬赏，未成交名额随时暂停退回。",
        "features": ["1:1 进入任务托管余额", "支持公开与团队悬赏发单", "未用完余额永久有效"],
        "requires_shipping": False,
    },
    {
        "sku_id": "tl_bounty_200",
        "category": "bounty_fund",
        "name": "常用悬赏包",
        "badge": "推荐",
        "price_cents": 20000,
        "original_price_cents": 20000,
        "grant_bounty_cents": 20000,
        "grant_tokens": 200000,
        "highlight": "到账 ¥200 任务金 + 赠 20 万 Token",
        "description": "适合高频数据核验、多机型兼容性巡检与众包任务发单，随单赠送视觉分析算力。",
        "features": ["到账 ¥200.00 任务托管金", "额外赠送 20 万 AI Token", "支持自动验真秒结与人工复核"],
        "requires_shipping": False,
    },
    {
        "sku_id": "tl_bounty_500",
        "category": "bounty_fund",
        "name": "商业项目包",
        "badge": "热销",
        "price_cents": 50000,
        "original_price_cents": 50000,
        "grant_bounty_cents": 50000,
        "grant_tokens": 1000000,
        "highlight": "到账 ¥500 任务金 + 赠 100 万 Token",
        "description": "面向运营团队的批量真机执行预算池，支持百级并发悬赏与完整截图存证回放。",
        "features": ["到账 ¥500.00 任务托管金", "额外赠送 100 万 AI Token", "双式账本明细可对账"],
        "requires_shipping": False,
    },
    {
        "sku_id": "tl_bounty_1000",
        "category": "bounty_fund",
        "name": "企业预算池",
        "badge": "大额",
        "price_cents": 100000,
        "original_price_cents": 100000,
        "grant_bounty_cents": 100000,
        "grant_tokens": 3000000,
        "highlight": "到账 ¥1,000 任务金 + 赠 300 万 Token",
        "description": "适合长期众包项目与全天候巡检队列，附赠高额云端视觉推理算力。",
        "features": ["到账 ¥1,000.00 任务托管金", "额外赠送 300 万 AI Token", "支持多蓝图并行发单"],
        "requires_shipping": False,
    },
    # 2. AI Token Packs (买 Token 的钱)
    {
        "sku_id": "tl_token_1m",
        "category": "ai_token",
        "name": "100 万 Token 体验包",
        "badge": "按量",
        "price_cents": 1900,
        "original_price_cents": 2500,
        "grant_bounty_cents": 0,
        "grant_tokens": 1000000,
        "highlight": "1,000,000 AI 推理 Token",
        "description": "约支持 300+ 次手机截图视觉识别（SoM）或 80+ 条微信视频号深度解析归档。",
        "features": ["永久有效不按月清零", "覆盖视觉识图与跨 App 规划", "异常失败自动免扣费"],
        "requires_shipping": False,
    },
    {
        "sku_id": "tl_token_5m",
        "category": "ai_token",
        "name": "500 万 Token 专业包",
        "badge": "推荐",
        "price_cents": 7900,
        "original_price_cents": 9500,
        "grant_bounty_cents": 0,
        "grant_tokens": 5000000,
        "highlight": "5,000,000 AI 推理 Token",
        "description": "约支持 1,600+ 次视觉步骤推理，适合每日定时视频号归档、私信巡检与自主 Agent。",
        "features": ["折合 ¥15.8 / 百万 Token", "支持 VLM 多模态看图与摘要", "与个人设备池自动共享"],
        "requires_shipping": False,
    },
    {
        "sku_id": "tl_token_20m",
        "category": "ai_token",
        "name": "2,000 万 Token 团队包",
        "badge": "超值",
        "price_cents": 26900,
        "original_price_cents": 38000,
        "grant_bounty_cents": 0,
        "grant_tokens": 20000000,
        "highlight": "20,000,000 AI 推理 Token",
        "description": "面向工作室与多机并行巡检的高性价比算力包，畅享全天候自主跨 App 执行。",
        "features": ["折合 ¥13.45 / 百万 Token", "多台在线手机共享额度", "全链路步骤推理可用"],
        "requires_shipping": False,
    },
    # 3. Official ESP32-S3 Hardware (买硬件的钱)
    {
        "sku_id": "tl_hw_single",
        "category": "hardware",
        "name": "灵指 ESP32-S3 单机标准版",
        "badge": "现货",
        "price_cents": 19900,
        "original_price_cents": 22900,
        "grant_bounty_cents": 0,
        "grant_tokens": 500000,
        "highlight": "1.83\" 瓷白状态屏执行器 × 1 + 赠 50 万 Token",
        "description": "出厂预刷最新灵指固件，机身背面附专属配对二维码，用 App 一扫即同步连上蓝牙与 Wi-Fi。",
        "features": ["免 Root 物理级蓝牙 HID 触控与键盘", "机身背面二维码一扫双连蓝牙+Wi-Fi", "顺丰包邮 · 附赠 50 万启动 Token"],
        "requires_shipping": True,
    },
    {
        "sku_id": "tl_hw_duo",
        "category": "hardware",
        "name": "灵指双机协同套装 (2 台装)",
        "badge": "推荐",
        "price_cents": 36900,
        "original_price_cents": 39800,
        "grant_bounty_cents": 0,
        "grant_tokens": 1500000,
        "highlight": "ESP32-S3 执行器 × 2 + 赠 150 万 Token",
        "description": "主力机 + 备用机双线运行，一台专跑微信视频号归档，一台接单巡检互不干扰。",
        "features": ["立省 ¥29 · 含 2 根 Type-C 供电线", "每台独立背面配对码开箱即连", "附赠 150 万云端 AI Token"],
        "requires_shipping": True,
    },
    {
        "sku_id": "tl_hw_studio5",
        "category": "hardware",
        "name": "工作室多机阵列包 (5 台装)",
        "badge": "省 ¥146",
        "price_cents": 84900,
        "original_price_cents": 99500,
        "grant_bounty_cents": 0,
        "grant_tokens": 5000000,
        "highlight": "ESP32-S3 执行器 × 5 + 赠 500 万 Token",
        "description": "面向自动化测试团队与多机众测机柜，每台均可独立直连云端 Server 或绑定手机蓝牙。",
        "features": ["折合 ¥169.8 / 台 · 顺丰包邮", "支持 Wi-Fi 直连与手机桥接双模", "附赠 500 万 AI Token 算力包"],
        "requires_shipping": True,
    },
]

SKU_MAP: dict[str, dict[str, Any]] = {item["sku_id"]: item for item in STORE_CATALOG}


def _get_unihub_client(request: Request) -> UniHubClient:
    client = getattr(request.app.state, "unihub", None)
    return client if isinstance(client, UniHubClient) else UniHubClient()


def _serialize_order(o: StoreOrder) -> dict[str, Any]:
    return {
        "id": o.id,
        "order_no": o.order_no,
        "category": o.category,
        "sku_id": o.sku_id,
        "title": o.title,
        "quantity": o.quantity,
        "unit_price_cents": o.unit_price_cents,
        "total_cents": o.total_cents,
        "provider": o.provider,
        "unihub_topup_id": o.unihub_topup_id,
        "code_url": o.code_url,
        "status": o.status,
        "fulfillment_status": o.fulfillment_status,
        "grant_tokens": o.grant_tokens,
        "grant_bounty_cents": o.grant_bounty_cents,
        "shipping": o.shipping_json or {},
        "meta": o.meta_json or {},
        "paid_at": o.paid_at.isoformat() if o.paid_at else None,
        "created_at": o.created_at.isoformat() if o.created_at else None,
    }


async def _fulfill_paid_order(session: AsyncSession, order: StoreOrder) -> bool:
    """Idempotently fulfills a paid StoreOrder into Wallet balance / AI Token credits / Hardware shipment."""
    if order.status == "paid":
        return False

    order.status = "paid"
    order.paid_at = utcnow()
    wallet = await ensure_wallet(session, order.user_id)

    if order.grant_bounty_cents > 0:
        await credit_available(
            session,
            user_id=order.user_id,
            amount_cents=order.grant_bounty_cents,
            idempotency_key=f"store_order:{order.id}:bounty_credit",
            entry_type="store_bounty_topup",
            ref_type="store_order",
            ref_id=order.id,
            memo=f"购买「{order.title}」入账任务悬赏余额",
        )

    if order.grant_tokens > 0:
        idem_tok = f"store_order:{order.id}:token_credit"
        exists_tok = (
            await session.execute(select(LedgerEntry).where(LedgerEntry.idempotency_key == idem_tok))
        ).scalar_one_or_none()
        if exists_tok is None:
            wallet.token_credits = (wallet.token_credits or 0) + order.grant_tokens
            wallet.updated_at = utcnow()
            session.add(
                LedgerEntry(
                    idempotency_key=idem_tok,
                    wallet_id=wallet.id,
                    user_id=order.user_id,
                    entry_type="store_token_pack",
                    amount_cents=order.total_cents if order.category == "ai_token" else 0,
                    balance_bucket="token_credits",
                    ref_type="store_order",
                    ref_id=order.id,
                    memo=f"购买「{order.title}」到账 {order.grant_tokens:,} AI Token",
                )
            )

    if order.category == "service_sub":
        sku = SKU_MAP.get(order.sku_id, {})
        days = int(sku.get("service_days") or 30) * max(1, order.quantity)
        u = await session.get(User, order.user_id)
        if u is not None:
            meta = dict(order.meta_json or {})
            sub_obj, _ = await ensure_wechat_cs_subscription(
                session,
                user=u,
                subscription_id=str(meta.get("subscription_id") or "") or None,
                create_new_instance=bool(meta.get("create_new_instance", False)),
                account_label=str(meta.get("account_label") or ""),
                plan_id=order.sku_id,
                extend_days=days,
            )
            meta["fulfilled_subscription_id"] = sub_obj.id
            order.meta_json = meta
        order.fulfillment_status = "credited"
        idem_sub = f"store_order:{order.id}:service_sub_paid"
        exists_sub = (
            await session.execute(select(LedgerEntry).where(LedgerEntry.idempotency_key == idem_sub))
        ).scalar_one_or_none()
        if exists_sub is None:
            session.add(
                LedgerEntry(
                    idempotency_key=idem_sub,
                    wallet_id=wallet.id,
                    user_id=order.user_id,
                    entry_type="store_service_sub",
                    amount_cents=order.total_cents,
                    balance_bucket="service_sub",
                    ref_type="store_order",
                    ref_id=order.id,
                    memo=f"订阅官方服务「{order.title}」（+{days} 天）",
                )
            )
    elif order.category == "hardware":
        order.fulfillment_status = "preparing_shipment"
        idem_hw = f"store_order:{order.id}:hardware_paid"
        exists_hw = (
            await session.execute(select(LedgerEntry).where(LedgerEntry.idempotency_key == idem_hw))
        ).scalar_one_or_none()
        if exists_hw is None:
            session.add(
                LedgerEntry(
                    idempotency_key=idem_hw,
                    wallet_id=wallet.id,
                    user_id=order.user_id,
                    entry_type="store_hardware_order",
                    amount_cents=order.total_cents,
                    balance_bucket="hardware_order",
                    ref_type="store_order",
                    ref_id=order.id,
                    memo=f"购买官方硬件「{order.title}」×{order.quantity}（待发货）",
                )
            )
    else:
        order.fulfillment_status = "credited"

    await session.flush()
    return True


@router.get("/catalog")
async def get_store_catalog():
    return {
        "currency": "CNY",
        "categories": STORE_CATEGORIES,
        "items": STORE_CATALOG,
        "providers": ["wechat", "alipay"],
        "custom_bounty_min_cents": 1000,
        "custom_bounty_max_cents": 5000000,
    }


@router.get("/orders")
async def list_store_orders(
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    res = await session.execute(
        select(StoreOrder)
        .where(StoreOrder.user_id == user.id)
        .order_by(StoreOrder.created_at.desc())
        .limit(50)
    )
    return {"items": [_serialize_order(o) for o in res.scalars().all()]}


class ShippingInfo(BaseModel):
    name: str = ""
    phone: str = ""
    address: str = ""
    note: str = ""


class CreateStoreOrderRequest(BaseModel):
    sku_id: str = Field(..., min_length=2, max_length=64)
    quantity: int = Field(default=1, ge=1, le=50)
    provider: str = Field(default="wechat")  # wechat | alipay
    custom_amount_cents: int | None = Field(default=None, ge=100, le=5000000)
    shipping: ShippingInfo | None = None
    unihub_access_token: str = ""
    subscription_id: str = ""
    create_new_instance: bool = False
    account_label: str = ""


@router.post("/orders", status_code=201)
async def create_store_order(
    req: CreateStoreOrderRequest,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """
    TouchLink-native checkout: creates an order for bounty funds, AI Token packs, or official ESP32 hardware,
    and silently invokes UniHub /api/device/topups in the backend to return an in-app WeChat/Alipay QR code.
    Never redirects users away to UniHub.
    """
    provider = req.provider.strip().lower()
    if provider not in ("wechat", "alipay"):
        raise HTTPException(status_code=422, detail="仅支持 wechat 或 alipay 支付方式")

    if req.sku_id == "tl_bounty_custom":
        if not req.custom_amount_cents or req.custom_amount_cents < 100:
            raise HTTPException(status_code=422, detail="自定义任务悬赏金最少为 ¥1.00")
        category = "bounty_fund"
        title = f"自定义任务悬赏金 (¥{req.custom_amount_cents / 100:.2f})"
        unit_price = req.custom_amount_cents
        qty = 1
        grant_bounty = req.custom_amount_cents
        grant_tokens = 0
        requires_shipping = False
    else:
        sku = SKU_MAP.get(req.sku_id)
        if not sku:
            raise HTTPException(status_code=404, detail="商品卡不存在或已下架")
        category = sku["category"]
        title = sku["name"]
        unit_price = int(sku["price_cents"])
        qty = req.quantity
        grant_bounty = int(sku["grant_bounty_cents"]) * qty
        grant_tokens = int(sku["grant_tokens"]) * qty
        requires_shipping = bool(sku["requires_shipping"])

    shipping_dict: dict[str, Any] = {}
    if requires_shipping:
        if not req.shipping or not req.shipping.name.strip() or not req.shipping.phone.strip() or not req.shipping.address.strip():
            raise HTTPException(status_code=422, detail="购买官方硬件请完整填写收货人、手机号与收货地址")
        shipping_dict = req.shipping.model_dump()

    total_cents = unit_price * qty
    order_no = f"TL{datetime.now(timezone.utc).strftime('%Y%m%d%H%M%S')}{secrets.token_hex(3).upper()}"

    unihub_topup_id = ""
    code_url = ""
    expires_at = ""
    payment_mode = "unihub_qr"

    client = _get_unihub_client(request)
    uh_token = req.unihub_access_token.strip()

    if uh_token and client.is_configured:
        try:
            await client.require_device_owner(uh_token, user.unihub_user_id)
            topup_resp = await client.create_device_topup(
                device_bearer=uh_token,
                provider=provider,
                amount_minor=total_cents,
                idempotency_key=order_no,
            )
        except UniHubError as exc:
            raise HTTPException(
                status_code=exc.status_code,
                detail=f"拉起收银台失败: {sanitize_upstream_message(exc.detail)}",
            ) from exc

        topup_obj = topup_resp.get("topup") if isinstance(topup_resp.get("topup"), dict) else topup_resp
        sess_obj = topup_resp.get("checkoutSession") if isinstance(topup_resp.get("checkoutSession"), dict) else {}
        unihub_topup_id = str(topup_obj.get("id") or topup_resp.get("id") or "").strip()
        code_url = str(
            sess_obj.get("codeUrl")
            or sess_obj.get("qrCodeUrl")
            or topup_resp.get("codeUrl")
            or topup_resp.get("qrCodeUrl")
            or topup_resp.get("payUrl")
            or ""
        ).strip()
        expires_at = str(sess_obj.get("expiresAt") or topup_obj.get("expiresAt") or "").strip()
    elif not settings.is_prod:
        payment_mode = "dev_mock_qr"
        unihub_topup_id = f"dev_tp_{secrets.token_hex(6)}"
        code_url = f"https://touchlink.quukk.com/pay/dev?order={order_no}&provider={provider}&cents={total_cents}"
    else:
        raise HTTPException(
            status_code=401,
            detail="请先使用账号重新登录以获取支付授权，再在灵指站内完成扫码支付",
        )

    order = StoreOrder(
        order_no=order_no,
        user_id=user.id,
        category=category,
        sku_id=req.sku_id,
        title=title,
        quantity=qty,
        unit_price_cents=unit_price,
        total_cents=total_cents,
        provider=provider,
        unihub_topup_id=unihub_topup_id,
        code_url=code_url,
        status="pending_pay",
        fulfillment_status="pending",
        grant_tokens=grant_tokens,
        grant_bounty_cents=grant_bounty,
        shipping_json=shipping_dict,
        meta_json={
            "payment_mode": payment_mode,
            "expires_at": expires_at,
            "subscription_id": req.subscription_id.strip(),
            "create_new_instance": bool(req.create_new_instance),
            "account_label": req.account_label.strip(),
        },
    )
    session.add(order)
    await session.commit()
    await session.refresh(order)

    return {
        "order": _serialize_order(order),
        "payment": {
            "mode": payment_mode,
            "provider": provider,
            "code_url": code_url,
            "topup_id": unihub_topup_id,
            "expires_at": expires_at,
            "can_dev_complete": payment_mode == "dev_mock_qr" and not settings.is_prod,
        },
    }


class PollOrderRequest(BaseModel):
    unihub_access_token: str = ""


@router.post("/orders/{order_id}/poll")
async def poll_store_order(
    order_id: str,
    req: PollOrderRequest,
    request: Request,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    order = await session.get(StoreOrder, order_id)
    if order is None or order.user_id != user.id:
        raise HTTPException(status_code=404, detail="订单不存在")

    if order.status == "paid":
        wallet = await ensure_wallet(session, user.id)
        return {
            "order": _serialize_order(order),
            "paid": True,
            "wallet": {
                "available_cents": wallet.available_cents,
                "frozen_escrow_cents": wallet.frozen_escrow_cents,
                "pending_claim_cents": wallet.pending_claim_cents,
                "token_credits": wallet.token_credits,
            },
        }

    client = _get_unihub_client(request)
    uh_token = req.unihub_access_token.strip()
    if uh_token and order.unihub_topup_id and not order.unihub_topup_id.startswith("dev_tp_") and client.is_configured:
        try:
            await client.require_device_owner(uh_token, user.unihub_user_id)
            tp = await client.get_device_topup(device_bearer=uh_token, topup_id=order.unihub_topup_id)
            tp_obj = tp.get("topup") if isinstance(tp.get("topup"), dict) else tp
            st = str(tp_obj.get("status") or "").lower()
            if st == "paid":
                await _fulfill_paid_order(session, order)
                await session.commit()
            elif st in ("expired", "failed", "cancelled"):
                order.status = st
                await session.commit()
        except UniHubError:
            pass

    wallet = await ensure_wallet(session, user.id)
    return {
        "order": _serialize_order(order),
        "paid": order.status == "paid",
        "wallet": {
            "available_cents": wallet.available_cents,
            "frozen_escrow_cents": wallet.frozen_escrow_cents,
            "pending_claim_cents": wallet.pending_claim_cents,
            "token_credits": wallet.token_credits,
        },
    }


@router.post("/orders/{order_id}/dev-complete")
async def dev_complete_store_order(
    order_id: str,
    user: User = Depends(get_current_user),
    session: AsyncSession = Depends(get_db_session),
):
    """Development-only helper to simulate QR scan payment completion locally without real money."""
    if settings.is_prod:
        raise HTTPException(status_code=403, detail="生产环境禁止模拟支付")
    order = await session.get(StoreOrder, order_id)
    if order is None or order.user_id != user.id:
        raise HTTPException(status_code=404, detail="订单不存在")
    await _fulfill_paid_order(session, order)
    await session.commit()
    wallet = await ensure_wallet(session, user.id)
    return {
        "order": _serialize_order(order),
        "paid": True,
        "wallet": {
            "available_cents": wallet.available_cents,
            "frozen_escrow_cents": wallet.frozen_escrow_cents,
            "pending_claim_cents": wallet.pending_claim_cents,
            "token_credits": wallet.token_credits,
        },
    }
