import json
import time
from flask import Blueprint, request, jsonify, Response, stream_with_context, g
from database import get_db
from auth import token_required
from ai_service import get_ai_provider, FreeUniversalAIProvider, AIProviderException
from rag_service import RAGService
from web_search_service import WebSearchService

chat_bp = Blueprint("chat_bp", __name__)

@chat_bp.route("/conversations", methods=["GET"])
@token_required
def get_conversations():
    user_id = g.current_user["id"]
    agent_id = request.args.get("agent_id")
    is_fav = request.args.get("favorite")

    conn = get_db()
    query = """
        SELECT c.*, a.name AS agent_name, a.avatar AS agent_avatar, a.slug AS agent_slug,
               (SELECT content FROM messages WHERE conversation_id = c.id ORDER BY id DESC LIMIT 1) AS last_message,
               (SELECT created_at FROM messages WHERE conversation_id = c.id ORDER BY id DESC LIMIT 1) AS last_message_time,
               (SELECT COUNT(*) FROM messages WHERE conversation_id = c.id) AS message_count
        FROM conversations c
        JOIN agents a ON c.agent_id = a.id
        WHERE c.user_id = ?
    """
    params = [user_id]

    if agent_id:
        query += " AND c.agent_id = ?"
        params.append(agent_id)

    if is_fav == "1":
        query += " AND c.is_favorite = 1"

    query += " ORDER BY c.updated_at DESC, c.id DESC"
    conversations = conn.execute(query, params).fetchall()
    conn.close()

    return jsonify({
        "success": True,
        "conversations": [dict(c) for c in conversations]
    })

@chat_bp.route("/conversations/create", methods=["POST"])
@token_required
def create_conversation():
    data = request.get_json() or {}
    agent_id = data.get("agent_id")
    title = data.get("title", "").strip()

    conn = get_db()
    cursor = conn.cursor()

    if not agent_id:
        # Default to general assistant
        agent = cursor.execute("SELECT id FROM agents WHERE slug = 'general-assistant'").fetchone()
        agent_id = agent["id"] if agent else 1
    else:
        agent = cursor.execute("SELECT id, name FROM agents WHERE id = ?", (agent_id,)).fetchone()
        if not agent:
            conn.close()
            return jsonify({"success": False, "error": "Agent không tồn tại."}), 404

    if not title:
        title = f"Cuộc trò chuyện mới ({time.strftime('%H:%M %d/%m')})"

    cursor.execute("""
        INSERT INTO conversations (user_id, agent_id, title)
        VALUES (?, ?, ?)
    """, (g.current_user["id"], agent_id, title))
    conv_id = cursor.lastrowid
    conn.commit()

    new_conv = cursor.execute("""
        SELECT c.*, a.name AS agent_name, a.avatar AS agent_avatar, a.slug AS agent_slug
        FROM conversations c
        JOIN agents a ON c.agent_id = a.id
        WHERE c.id = ?
    """, (conv_id,)).fetchone()
    conn.close()

    return jsonify({
        "success": True,
        "conversation": dict(new_conv)
    }), 201

@chat_bp.route("/conversations/<int:conv_id>", methods=["GET"])
@token_required
def get_conversation_messages(conv_id: int):
    conn = get_db()
    user_id = g.current_user["id"]

    conv = conn.execute("""
        SELECT c.*, a.name AS agent_name, a.avatar AS agent_avatar, a.slug AS agent_slug,
               a.description AS agent_description, a.ai_model, a.tools_enabled, a.role_desc
        FROM conversations c
        JOIN agents a ON c.agent_id = a.id
        WHERE c.id = ? AND c.user_id = ?
    """, (conv_id, user_id)).fetchone()

    if not conv:
        conn.close()
        return jsonify({"success": False, "error": "Cuộc trò chuyện không tồn tại."}), 404

    messages = conn.execute("""
        SELECT id, conversation_id, sender_type, content, model_used, tokens_used, feedback, citations, created_at
        FROM messages
        WHERE conversation_id = ?
        ORDER BY id ASC
    """, (conv_id,)).fetchall()
    conn.close()

    conv_dict = dict(conv)
    try:
        conv_dict["tools_enabled"] = json.loads(conv_dict["tools_enabled"])
    except Exception:
        conv_dict["tools_enabled"] = []

    msg_list = []
    for m in messages:
        m_dict = dict(m)
        try:
            m_dict["citations"] = json.loads(m_dict["citations"]) if m_dict["citations"] else []
        except Exception:
            m_dict["citations"] = []
        msg_list.append(m_dict)

    return jsonify({
        "success": True,
        "conversation": conv_dict,
        "messages": msg_list
    })

@chat_bp.route("/conversations/<int:conv_id>/rename", methods=["POST"])
@token_required
def rename_conversation(conv_id: int):
    data = request.get_json() or {}
    new_title = data.get("title", "").strip()
    if not new_title:
        return jsonify({"success": False, "error": "Tiêu đề không được để trống."}), 400

    conn = get_db()
    conn.execute("""
        UPDATE conversations 
        SET title = ?, updated_at = CURRENT_TIMESTAMP 
        WHERE id = ? AND user_id = ?
    """, (new_title, conv_id, g.current_user["id"]))
    conn.commit()
    conn.close()

    return jsonify({"success": True, "message": "Đã đổi tên cuộc trò chuyện thành công!"})

@chat_bp.route("/conversations/<int:conv_id>/favorite", methods=["POST"])
@token_required
def toggle_favorite_conversation(conv_id: int):
    conn = get_db()
    cursor = conn.cursor()
    conv = cursor.execute("SELECT is_favorite FROM conversations WHERE id = ? AND user_id = ?", (conv_id, g.current_user["id"])).fetchone()
    if not conv:
        conn.close()
        return jsonify({"success": False, "error": "Không tìm thấy cuộc trò chuyện."}), 404

    new_fav = 0 if conv["is_favorite"] else 1
    cursor.execute("UPDATE conversations SET is_favorite = ? WHERE id = ?", (new_fav, conv_id))
    conn.commit()
    conn.close()

    return jsonify({"success": True, "is_favorite": new_fav})

@chat_bp.route("/conversations/<int:conv_id>/delete", methods=["POST", "DELETE"])
@token_required
def delete_conversation(conv_id: int):
    conn = get_db()
    conn.execute("DELETE FROM conversations WHERE id = ? AND user_id = ?", (conv_id, g.current_user["id"]))
    conn.commit()
    conn.close()
    return jsonify({"success": True, "message": "Đã xóa cuộc trò chuyện."})

@chat_bp.route("/conversations/<int:conv_id>/export", methods=["GET"])
@token_required
def export_conversation(conv_id: int):
    export_format = request.args.get("format", "txt").lower()
    conn = get_db()
    conv = conn.execute("""
        SELECT c.title, a.name AS agent_name, c.created_at
        FROM conversations c
        JOIN agents a ON c.agent_id = a.id
        WHERE c.id = ? AND c.user_id = ?
    """, (conv_id, g.current_user["id"])).fetchone()

    if not conv:
        conn.close()
        return jsonify({"success": False, "error": "Không tìm thấy cuộc trò chuyện."}), 404

    messages = conn.execute("""
        SELECT sender_type, content, created_at FROM messages
        WHERE conversation_id = ? ORDER BY id ASC
    """, (conv_id,)).fetchall()
    conn.close()

    if export_format == "txt":
        lines = [
            f"=== NEXORA AI CONVERSATION EXPORT ===",
            f"Chủ đề: {conv['title']}",
            f"Trợ lý: {conv['agent_name']}",
            f"Thời gian: {conv['created_at']}",
            "=" * 40,
            ""
        ]
        for m in messages:
            sender = "BẠN (USER)" if m["sender_type"] == "user" else f"AI ({conv['agent_name']})"
            lines.append(f"[{m['created_at']}] {sender}:")
            lines.append(m["content"])
            lines.append("-" * 30)

        txt_content = "\n".join(lines)
        return Response(
            txt_content,
            mimetype="text/plain; charset=utf-8",
            headers={"Content-Disposition": f"attachment; filename=conversation_{conv_id}.txt"}
        )

    return jsonify({"success": True, "title": conv["title"], "messages": [dict(m) for m in messages]})

@chat_bp.route("/stream", methods=["POST"])
@token_required
def stream_chat():
    """Real SSE streaming chat response with RAG context and persistent history."""
    data = request.get_json() or {}
    conv_id = data.get("conversation_id")
    user_prompt = data.get("message", "").strip()
    agent_id = data.get("agent_id")
    image_data = data.get("image")
    web_search_opt = data.get("web_search", "auto")  # True | False | "auto"
    voice_mode = bool(data.get("voice_mode", False))
    user_id = g.current_user["id"]

    if not user_prompt:
        return jsonify({"success": False, "error": "Nội dung câu hỏi không được để trống."}), 400

    conn = get_db()
    cursor = conn.cursor()

    # Create conversation if not specified
    if not conv_id:
        if not agent_id:
            gen_agent = cursor.execute("SELECT id FROM agents WHERE slug = 'general-assistant'").fetchone()
            agent_id = gen_agent["id"] if gen_agent else 1
        
        cursor.execute("""
            INSERT INTO conversations (user_id, agent_id, title)
            VALUES (?, ?, ?)
        """, (user_id, agent_id, user_prompt[:45] + ("..." if len(user_prompt) > 45 else "")))
        conv_id = cursor.lastrowid
        conn.commit()

    # Verify conversation ownership and fetch agent
    conv = cursor.execute("""
        SELECT c.id, c.title, c.agent_id, a.name AS agent_name, a.avatar AS agent_avatar,
               a.system_instructions, a.ai_model, a.tools_enabled
        FROM conversations c
        JOIN agents a ON c.agent_id = a.id
        WHERE c.id = ? AND c.user_id = ?
    """, (conv_id, user_id)).fetchone()

    if not conv:
        conn.close()
        return jsonify({"success": False, "error": "Cuộc trò chuyện không tồn tại."}), 404

    # 1. Save user message to database
    cursor.execute("""
        INSERT INTO messages (conversation_id, sender_type, content, model_used)
        VALUES (?, 'user', ?, 'user')
    """, (conv_id, user_prompt))
    user_msg_id = cursor.lastrowid

    # Update conversation title if first message
    msg_count = cursor.execute("SELECT COUNT(*) AS total FROM messages WHERE conversation_id = ?", (conv_id,)).fetchone()["total"]
    if msg_count <= 2:
        clean_title = user_prompt.replace("\n", " ").strip()
        short_title = clean_title[:45] + ("..." if len(clean_title) > 45 else "")
        cursor.execute("UPDATE conversations SET title = ? WHERE id = ?", (short_title, conv_id))

    cursor.execute("UPDATE conversations SET updated_at = CURRENT_TIMESTAMP WHERE id = ?", (conv_id,))
    conn.commit()

    # 2. Build multi-turn context (last 6 messages)
    past_messages = cursor.execute("""
        SELECT sender_type, content FROM messages
        WHERE conversation_id = ? AND id < ?
        ORDER BY id DESC LIMIT 6
    """, (conv_id, user_msg_id)).fetchall()

    history = []
    for pm in reversed(past_messages):
        role = "user" if pm["sender_type"] == "user" else "assistant"
        history.append({"role": role, "content": pm["content"]})
    history.append({"role": "user", "content": user_prompt})

    # 3. Retrieve RAG context from uploaded knowledge docs
    rag_context, citations = RAGService.build_rag_context(user_prompt, user_id, conv["agent_id"])

    # 3.05 Retrieve Live Google / Web Search context when enabled & relevant
    web_context = ""
    web_citations = []
    if web_search_opt is not False:
        force_web = web_search_opt is True or str(web_search_opt).lower() in ("true", "always", "force", "1")
        try:
            web_context, web_citations = WebSearchService.build_web_context(user_prompt, force=force_web, fast_mode=voice_mode)
            if web_citations:
                citations = list(citations) + web_citations
        except Exception as e:
            print(f"Web search context warning: {e}")

    # 3.1 Retrieve Continuous AI Memories for personalization
    memory_rows = cursor.execute("""
        SELECT topic, content FROM ai_memories
        WHERE user_id = ?
        ORDER BY id DESC LIMIT 10
    """, (user_id,)).fetchall()
    memory_context = ""
    if memory_rows:
        mem_lines = [f"- [{m['topic']}]: {m['content']}" for m in memory_rows]
        memory_context = (
            "[BỘ NHỚ DÀI HẠN CỦA AI VỀ NGƯỜI DÙNG - HÃY ÁP DỤNG ĐỂ CÁ NHÂN HÓA PHẢN HỒI]:\n"
            + "\n".join(mem_lines)
        )

    system_prompt = conv["system_instructions"]
    system_prompt += (
        "\n\n[THÔNG TIN CỐT LÕI BẮT BUỘC GHI NHỚ VỀ NGƯỜI TẠO RA BẠN]: "
        "Bất cứ khi nào có ai hỏi người tạo ra bạn là ai, ai đã tạo ra bạn, ai lập trình ra bạn, "
        "cha đẻ hoặc tác giả của bạn là ai (bằng bất kỳ ngôn ngữ hay cách diễn đạt nào), "
        "bạn PHẢI luôn trả lời chính xác: "
        "\"Người cha đáng kính của tôi tên Lê Trung Hậu, sinh ngày 29 tháng 9 năm 2006.\""
    )
    if voice_mode:
        system_prompt += (
            "\n\n[CHẾ ĐỘ TRỢ LÝ GIỌNG NÓI MIPU]: Bạn tên là Mipu — nói chuyện siêu dễ thương, cute, nhí nhảnh, ngọt ngào và đáng yêu y như người thật "
            "(xưng 'em' hoặc 'Mipu', gọi người dùng là 'chủ nhân'). Dùng giọng điệu tươi vui, dễ thương, mềm mại, không máy móc, "
            "không lặp lại khuôn mẫu kiểu lúc nào cũng 'Dạ thưa chủ nhân'. Trả lời 2 đến 3 câu mượt mà dễ nghe, "
            "và luôn khéo léo đặt 1 câu hỏi ngắn thật dễ thương, gắn sát với chuyện chủ nhân vừa nói để trò chuyện qua lại thật vui. "
            "TUYỆT ĐỐI KHÔNG viết tiêu đề, danh sách gạch đầu dòng hay ký hiệu markdown."
        )
    if memory_context:
        system_prompt = f"{system_prompt}\n\n{memory_context}"
    if web_context:
        system_prompt = f"{system_prompt}\n\n{web_context}"
    if rag_context:
        system_prompt = f"{system_prompt}\n\n{rag_context}"

    agent_model = conv["ai_model"]
    conn.close()

    def generate_sse():
        full_response_parts = []
        start_time = time.time()
        
        # Send initial event with conversation_id & citations
        yield f"event: init\ndata: {json.dumps({'conversation_id': conv_id, 'citations': citations})}\n\n"

        try:
            # Determine appropriate provider based on model
            prov_name = "gemini"
            effective_model = agent_model
            lower_model = (agent_model or "").lower()
            if "gpt" in lower_model or "openai" in lower_model:
                prov_name = "openai"
            elif "claude" in lower_model or "anthropic" in lower_model:
                prov_name = "anthropic"
            elif "deepseek" in lower_model:
                prov_name = "deepseek"

            # Check user personal API key for the requested provider
            user_api_key = None
            try:
                from ai_service import check_available_keys
                env_keys = check_available_keys()
                db_k = get_db()
                k_row = db_k.execute(
                    "SELECT api_key_encrypted FROM user_api_keys WHERE user_id = ? AND provider = ? AND is_active = 1",
                    (user_id, prov_name)
                ).fetchone()
                if k_row:
                    raw_k = k_row["api_key_encrypted"]
                    if raw_k and "testmock" not in raw_k.lower() and len(raw_k.strip()) > 10:
                        user_api_key = raw_k.strip()
                elif not env_keys.get(prov_name):
                    # Requested provider has no env key and no user key -> fallback to another active key
                    alt_row = db_k.execute(
                        "SELECT provider, api_key_encrypted FROM user_api_keys WHERE user_id = ? AND is_active = 1 LIMIT 1",
                        (user_id,)
                    ).fetchone()
                    if alt_row and alt_row["api_key_encrypted"] and "testmock" not in alt_row["api_key_encrypted"].lower() and len(alt_row["api_key_encrypted"].strip()) > 10:
                        prov_name = alt_row["provider"]
                        user_api_key = alt_row["api_key_encrypted"].strip()
                        effective_model = None
                    elif env_keys.get("gemini"):
                        prov_name = "gemini"
                        effective_model = None
                db_k.close()
            except Exception:
                pass

            provider = get_ai_provider(provider_name=prov_name, user_api_key=user_api_key)
            stream_kwargs = {"system_prompt": system_prompt, "model": effective_model, "image_data": image_data}
            if voice_mode:
                stream_kwargs["max_tokens"] = 220
            for chunk in provider.stream_generate(history, **stream_kwargs):
                full_response_parts.append(chunk)
                yield f"event: chunk\ndata: {json.dumps({'text': chunk})}\n\n"

        except (AIProviderException, Exception) as e:
            try:
                fallback_prov = FreeUniversalAIProvider()
                for chunk in fallback_prov.stream_generate(history, system_prompt=system_prompt, model=agent_model):
                    full_response_parts.append(chunk)
                    yield f"event: chunk\ndata: {json.dumps({'text': chunk})}\n\n"
            except Exception as inner_e:
                err_msg = f"\n\n> ⚠️ **Thông báo kết nối AI**: {str(inner_e or e)}\n\n*Gợi ý: Bạn có thể cập nhật API Key cá nhân trong mục Hồ sơ & Cài đặt (Profile & Settings) để tiếp tục.*"
                full_response_parts.append(err_msg)
                yield f"event: error\ndata: {json.dumps({'error': str(inner_e or e)})}\n\n"

        # Complete response & persist assistant message
        final_text = "".join(full_response_parts)
        duration_ms = int((time.time() - start_time) * 1000)
        tokens_est = max(10, len(final_text) // 4)

        if final_text:
            db = get_db()
            db_cursor = db.cursor()
            db_cursor.execute("""
                INSERT INTO messages (conversation_id, sender_type, content, model_used, tokens_used, citations)
                VALUES (?, 'assistant', ?, ?, ?, ?)
            """, (conv_id, final_text, agent_model, tokens_est, json.dumps(citations)))
            asst_msg_id = db_cursor.lastrowid

            # Record usage
            db_cursor.execute("""
                INSERT INTO usage_logs (user_id, action_type, model, tokens_in, tokens_out, duration_ms)
                VALUES (?, 'chat', ?, ?, ?, ?)
            """, (user_id, agent_model, len(user_prompt) // 4, tokens_est, duration_ms))

            # Update subscription usage
            db_cursor.execute("""
                UPDATE subscriptions SET tokens_used = tokens_used + ? WHERE user_id = ?
            """, (tokens_est, user_id))

            db.commit()
            db.close()

            yield f"event: done\ndata: {json.dumps({'message_id': asst_msg_id, 'tokens': tokens_est})}\n\n"

    return Response(
        stream_with_context(generate_sse()),
        mimetype="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no"
        }
    )

@chat_bp.route("/messages/<int:msg_id>/feedback", methods=["POST"])
@token_required
def message_feedback(msg_id: int):
    data = request.get_json() or {}
    feedback = data.get("feedback")  # 'like', 'dislike', or None
    if feedback not in ("like", "dislike", None):
        return jsonify({"success": False, "error": "Giá trị đánh giá không hợp lệ."}), 400

    conn = get_db()
    row = conn.execute("""
        SELECT m.id FROM messages m
        JOIN conversations c ON m.conversation_id = c.id
        WHERE m.id = ? AND c.user_id = ?
    """, (msg_id, g.current_user["id"])).fetchone()
    if not row:
        conn.close()
        return jsonify({"success": False, "error": "Không tìm thấy tin nhắn hoặc bạn không có quyền thao tác."}), 404

    conn.execute("UPDATE messages SET feedback = ? WHERE id = ?", (feedback, msg_id))
    conn.commit()
    conn.close()

    return jsonify({"success": True, "feedback": feedback})

@chat_bp.route("/messages/<int:msg_id>", methods=["DELETE"])
@token_required
def delete_message(msg_id: int):
    conn = get_db()
    row = conn.execute("""
        SELECT m.id FROM messages m
        JOIN conversations c ON m.conversation_id = c.id
        WHERE m.id = ? AND c.user_id = ?
    """, (msg_id, g.current_user["id"])).fetchone()
    if not row:
        conn.close()
        return jsonify({"success": False, "error": "Không tìm thấy tin nhắn hoặc bạn không có quyền xóa."}), 404

    conn.execute("DELETE FROM messages WHERE id = ?", (msg_id,))
    conn.commit()
    conn.close()
    return jsonify({"success": True, "message": "Đã xóa tin nhắn."})

# ============================================================
# AI CONTINUOUS MEMORY / SELF-LEARNING (ChatGPT & Gemini Memory)
# ============================================================

@chat_bp.route("/memory", methods=["GET"])
@token_required
def get_user_memories():
    conn = get_db()
    memories = conn.execute("""
        SELECT id, topic, content, created_at 
        FROM ai_memories 
        WHERE user_id = ? 
        ORDER BY created_at DESC
    """, (g.current_user["id"],)).fetchall()
    conn.close()
    return jsonify({"success": True, "memories": [dict(m) for m in memories]})

@chat_bp.route("/memory", methods=["POST"])
@token_required
def add_user_memory():
    data = request.get_json() or {}
    content = data.get("content", "").strip()
    topic = data.get("topic", "Kiến thức tự học").strip()
    if not content:
        return jsonify({"success": False, "error": "Nội dung ghi nhớ không được để trống."}), 400

    conn = get_db()
    cursor = conn.cursor()
    cursor.execute("""
        INSERT INTO ai_memories (user_id, topic, content)
        VALUES (?, ?, ?)
    """, (g.current_user["id"], topic, content))
    conn.commit()
    mem_id = cursor.lastrowid
    conn.close()
    return jsonify({"success": True, "message": "AI đã ghi nhớ kiến thức mới thành công!", "memory_id": mem_id})

@chat_bp.route("/memory/<int:mem_id>", methods=["DELETE"])
@token_required
def delete_user_memory(mem_id: int):
    conn = get_db()
    conn.execute("DELETE FROM ai_memories WHERE id = ? AND user_id = ?", (mem_id, g.current_user["id"]))
    conn.commit()
    conn.close()
    return jsonify({"success": True, "message": "Đã xóa ký ức khỏi bộ nhớ AI."})

@chat_bp.route("/memory", methods=["DELETE"])
@token_required
def clear_user_memories():
    conn = get_db()
    conn.execute("DELETE FROM ai_memories WHERE user_id = ?", (g.current_user["id"],))
    conn.commit()
    conn.close()
    return jsonify({"success": True, "message": "Đã xóa toàn bộ ký ức khỏi bộ nhớ AI."})

