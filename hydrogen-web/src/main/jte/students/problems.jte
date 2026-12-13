@import org.hydrogen.web.students.FormState
@param FormState form
@if(form.hasProblems())
<div class="sx-problems" role="alert">
    <strong>This was not saved. Please fix:</strong>
    <ul>
        @for (var problem : form.problems())
            <li>${problem.message()}</li>
        @endfor
    </ul>
</div>
@endif
