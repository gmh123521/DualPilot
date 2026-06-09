package cn.mahir.dual.pilot.document.service.impl;

import cn.mahir.dual.pilot.document.entity.TableMeta;
import cn.mahir.dual.pilot.document.mapper.TableMetaMapper;
import cn.mahir.dual.pilot.document.service.KnowEngineTableMetaService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;

/**
 * 知识片段表 Service 实现类
 */
@Service
public class KnowEngineTableMetaServiceImpl extends ServiceImpl<TableMetaMapper, TableMeta> implements KnowEngineTableMetaService {
}
