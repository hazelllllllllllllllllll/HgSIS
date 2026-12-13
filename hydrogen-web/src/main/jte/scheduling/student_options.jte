@import java.util.List
@import org.hydrogen.domain.scheduling.SchedulableStudent
@param List<SchedulableStudent> matches
@param String q
@param String selectedId
<option value="">@if(q.isEmpty())Search for a student first@elseif(matches.isEmpty())No students match "${q}"@else Choose student (${matches.size()} shown)@endif</option>
@for (var st : matches)
<option value="${st.id()}" selected="${selectedId.equals(Long.toString(st.id()))}">${st.displayName()}@if(st.sisId() != null) (${st.sisId()}@if(st.gradeLevel() != null) · Grade ${st.gradeLevel()}@endif)@endif</option>
@endfor
