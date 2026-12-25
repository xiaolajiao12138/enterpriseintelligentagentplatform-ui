package com.shenzhenenergy.newplatform.persistence.runtime;

import com.shenzhenenergy.newplatform.persistence.runtime.CreationRows.*;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface CreationMapper {
    ProposalRow findProposal(@Param("id") String id);
    ProposalRow findActiveRun(@Param("run") String run);
    int insertProposal(@Param("row") ProposalRow row);
    int updateProposal(@Param("row") ProposalRow row, @Param("expected") long expected);
    List<StepRow> listSteps(@Param("proposal") String proposal);
    int insertStep(@Param("row") StepRow row);
    int updateStep(@Param("row") StepRow row, @Param("expected") long expected);
    int usedActionKey(@Param("proposal") String proposal, @Param("key") String key);
}
