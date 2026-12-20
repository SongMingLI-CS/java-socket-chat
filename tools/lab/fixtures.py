"""Fixed synthetic rows for new disposable schemas; standalone servers never import these."""


def add_history(sql):
    # Stable synthetic history for the UI, in a dedicated schema with no other users.
    records = [
        ("peach", "陈一一", 3, "傍晚的云超好看！", 12, 1),
        ("sail", "陆沉", 9, "收到，谢谢啦", 23, 0),
        ("coco", "许小满", 4, "我在图书馆一楼靠窗的位置", 52, 0),
        ("cloud", "程屿", 1, "这两张照片你更喜欢哪张？", 120, 2),
        ("star", "宋星遥", 11, "周日见 🌙", 1150, 0),
        ("momo", "小鱼", 6, "下次再一起去吃面吧", 1760, 0),
        ("bear", "团子", 8, "晚安！", 3370, 0),
    ]
    for u, n, face, line, minutes, unread in reversed(records):
        ts = "DATE_SUB(NOW(), INTERVAL " + str(minutes) + " MINUTE)"
        sql(f"""INSERT INTO users(qq_id,nickname,avatar_url,password) VALUES ('{u}','{n}','preset:{face}','disabled');
        INSERT INTO friends(user_id,friend_id) VALUES('azuki','{u}'),('{u}','azuki');
        INSERT INTO messages(from_id,to_id,content,msg_type,send_time,is_read) VALUES ('{u}','azuki','{line}','PRIVATE_CHAT',{ts},{0 if unread else 1});""")
        if unread > 1:
            sql(f"""INSERT INTO messages(from_id,to_id,content,msg_type,send_time,is_read)
                 VALUES ('{u}','azuki','我选有小船的那张 ⛵','PRIVATE_CHAT',{ts},0)""")
    sql("""INSERT INTO chat_groups(name,owner_id) VALUES ('光影社 · 一起拍照','cloud');
    INSERT INTO group_members(group_id,qq_id) VALUES (1,'azuki'),(1,'cloud'),(1,'coco'),(1,'sail');
    INSERT INTO messages(from_id,to_id,content,msg_type,send_time,is_read)
      VALUES ('cloud','1','明天六点半，桥边集合','GROUP_CHAT',DATE_SUB(NOW(),INTERVAL 8 MINUTE),0);
    INSERT INTO conversation_pref(user_id,is_group,peer_id,muted) VALUES ('azuki',1,'1',1);""")
