package com.stgd.voice.server.component;

import com.stgd.voice.mapper.RoomMapper;
import com.stgd.voice.model.entity.Room;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 房间内存注册表：启动时把数据库中的房间全量加载到内存，运行期维护房间增删改的内存副本。
 * 仅负责房间数据的存取；成员进出房间与广播编排由 ConnectManager 统一协调。
 */
@Component
public class RoomManager {

	private final ConcurrentHashMap<Integer, Room> roomMap = new ConcurrentHashMap<>();

	@Resource
	private RoomMapper roomMapper;

	@PostConstruct
	public void init() {
		System.out.println("正在初始化房间...");
		// 加载所有房间到内存
		List<Room> roomList = roomMapper.selectAll();
		roomList.forEach(room -> roomMap.put(room.getId(), room));
		System.out.println("房间初始化完成");
	}

	public void addRoom(Room room) {
		if (room == null) return;
		// 仅更新内存；房间列表广播由增删改入口显式触发，避免入房等场景重复全量广播
		roomMap.put(room.getId(), room);
	}

	/** 从内存移除房间（仅移除映射，成员通知与广播由调用方编排） */
	public Room removeRoom(Integer id) {
		if (id == null) return null;
		return roomMap.remove(id);
	}

	public Room findRoomById(Integer id) {
		if (id == null) return null;
		return roomMap.get(id);
	}

	public List<Room> getAllRoom() {
		return new ArrayList<>(roomMap.values());
	}
}
